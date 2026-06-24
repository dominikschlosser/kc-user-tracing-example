package com.example.keycloak.tracing;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import org.jboss.logging.Logger;
import org.keycloak.events.Event;
import org.keycloak.events.EventListenerProvider;
import org.keycloak.events.admin.AdminEvent;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import org.keycloak.models.UserSessionModel;
import org.keycloak.sessions.AuthenticationSessionModel;
import org.keycloak.tracing.TracingProvider;

import java.util.Map;

/**
 * Records the semantic outcome of a flow as spans inside the per-flow trace, and also
 * enriches the live native request span so the native trace is searchable too.
 *
 * <ul>
 *   <li><b>LOGIN</b> → a {@code kc.login.result} span (OK) carrying {@code enduser.id},
 *       {@code kc.session.sid}, client, correlation id; plus a {@code kc.login.bridge}
 *       event on the native span tying {@code state} ↔ {@code sid}.</li>
 *   <li><b>LOGIN_ERROR</b> → a {@code kc.login.result} span (ERROR) with the precise
 *       reason; {@code enduser.id} when the user was known, else {@code kc.username}.</li>
 *   <li><b>IDENTITY_PROVIDER_LOGIN / *_FIRST_LOGIN</b> → a {@code kc.idp.callback} span
 *       tagged with the IdP alias (e.g. bundid).</li>
 * </ul>
 *
 * Flow-trace parenting uses the trace/span ids stored by the correlation authenticator,
 * read from the user session on success or the auth session on failure / IdP callback.
 */
public class TracingEventListenerProvider implements EventListenerProvider {

    private static final Logger log = Logger.getLogger(TracingEventListenerProvider.class);

    private final KeycloakSession session;

    TracingEventListenerProvider(KeycloakSession session) {
        this.session = session;
    }

    @Override
    public void onEvent(Event event) {
        try {
            switch (event.getType()) {
                case LOGIN -> handleLogin(event);
                case LOGIN_ERROR -> handleLoginError(event);
                case IDENTITY_PROVIDER_LOGIN, IDENTITY_PROVIDER_FIRST_LOGIN -> handleIdpCallback(event);
                default -> {
                    // Extend for LOGOUT, REFRESH_TOKEN, CODE_TO_TOKEN, etc.
                }
            }
        } catch (RuntimeException e) {
            log.debugf(e, "Tracing event listener failed for %s (ignored)", event.getType());
        }
    }

    private void handleLogin(Event event) {
        String correlationId = lookupCorrelationId(event);
        String sid = event.getSessionId();
        String[] flow = flowIds(event);

        // Result span inside the flow trace.
        Span result = TracingFlow
                .childBuilder(session, TracingAttributes.SPAN_RESULT, flow[0], flow[1])
                .startSpan();
        tagCommon(result, event);
        setIf(result, TracingAttributes.ATTR_CORRELATION_ID, correlationId);
        setIf(result, TracingAttributes.ATTR_SID, sid);
        result.setStatus(StatusCode.OK);
        result.end();

        // Bridge on the native request span: state <-> sid, queryable in the native trace.
        Span native_ = currentSpan();
        if (native_ != null) {
            tagCommon(native_, event);
            setIf(native_, TracingAttributes.ATTR_CORRELATION_ID, correlationId);
            setIf(native_, TracingAttributes.ATTR_SID, sid);
            native_.addEvent("kc.login.bridge", Attributes.of(
                    AttributeKey.stringKey(TracingAttributes.ATTR_CORRELATION_ID), nz(correlationId),
                    AttributeKey.stringKey(TracingAttributes.ATTR_SID), nz(sid)));
        }
    }

    private void handleLoginError(Event event) {
        // No user session on failure — correlate via the auth session only.
        String correlationId = lookupCorrelationIdFromAuthSession();
        String[] flow = flowIds(event);
        String error = event.getError() != null ? event.getError() : "login_error";

        Span result = TracingFlow
                .childBuilder(session, TracingAttributes.SPAN_RESULT, flow[0], flow[1])
                .startSpan();
        tagCommon(result, event);
        setIf(result, TracingAttributes.ATTR_CORRELATION_ID, correlationId);
        result.setAttribute(TracingAttributes.ATTR_ERROR, error);
        result.setStatus(StatusCode.ERROR, error);
        result.end();

        Span native_ = currentSpan();
        if (native_ != null) {
            tagCommon(native_, event);
            setIf(native_, TracingAttributes.ATTR_CORRELATION_ID, correlationId);
            native_.setAttribute(TracingAttributes.ATTR_ERROR, error);
            native_.addEvent("kc.login.failed");
            native_.setStatus(StatusCode.ERROR, error);
        }
    }

    private void handleIdpCallback(Event event) {
        String[] flow = flowIds(event);
        String alias = detail(event, "identity_provider");

        Span idp = TracingFlow
                .childBuilder(session, TracingAttributes.SPAN_IDP_CALLBACK, flow[0], flow[1])
                .startSpan();
        tagCommon(idp, event);
        setIf(idp, TracingAttributes.ATTR_IDP_ALIAS, alias);
        idp.end();
    }

    private void tagCommon(Span span, Event event) {
        setIf(span, TracingAttributes.ATTR_EVENT_TYPE, event.getType().name());
        setIf(span, TracingAttributes.ATTR_REALM_ID, event.getRealmId());
        setIf(span, TracingAttributes.ATTR_CLIENT, event.getClientId());
        // Present on success AND on "user found but auth failed"; absent for user_not_found.
        setIf(span, TracingAttributes.ATTR_ENDUSER_ID, event.getUserId());
        setIf(span, TracingAttributes.ATTR_IP, event.getIpAddress());

        setIf(span, TracingAttributes.ATTR_USERNAME, detail(event, "username"));
        setIf(span, TracingAttributes.ATTR_AUTH_METHOD, detail(event, "auth_method"));
        setIf(span, TracingAttributes.ATTR_IDP, detail(event, "identity_provider"));
    }

    /** {trace_id, span_id} of the flow root: from the user session (success) or auth session. */
    private String[] flowIds(Event event) {
        UserSessionModel userSession = userSession(event);
        if (userSession != null) {
            String t = userSession.getNote(TracingAttributes.NOTE_FLOW_TRACE_ID);
            String s = userSession.getNote(TracingAttributes.NOTE_FLOW_SPAN_ID);
            if (t != null && s != null) {
                return new String[]{t, s};
            }
        }
        AuthenticationSessionModel authSession = session.getContext().getAuthenticationSession();
        if (authSession != null) {
            return new String[]{
                    authSession.getAuthNote(TracingAttributes.NOTE_FLOW_TRACE_ID),
                    authSession.getAuthNote(TracingAttributes.NOTE_FLOW_SPAN_ID)};
        }
        return new String[]{null, null};
    }

    private String lookupCorrelationId(Event event) {
        UserSessionModel userSession = userSession(event);
        if (userSession != null) {
            String cid = userSession.getNote(TracingAttributes.NOTE_CORRELATION_ID);
            if (cid != null && !cid.isBlank()) {
                return cid;
            }
        }
        return lookupCorrelationIdFromAuthSession();
    }

    private String lookupCorrelationIdFromAuthSession() {
        AuthenticationSessionModel authSession = session.getContext().getAuthenticationSession();
        if (authSession == null) {
            return null;
        }
        String cid = authSession.getAuthNote(TracingAttributes.NOTE_CORRELATION_ID);
        if (cid != null && !cid.isBlank()) {
            return cid;
        }
        return authSession.getClientNote(TracingAttributes.STATE_PARAM);
    }

    private UserSessionModel userSession(Event event) {
        String sid = event.getSessionId();
        if (sid == null) {
            return null;
        }
        RealmModel realm = resolveRealm(event.getRealmId());
        return realm != null ? session.sessions().getUserSession(realm, sid) : null;
    }

    private RealmModel resolveRealm(String realmId) {
        RealmModel ctxRealm = session.getContext().getRealm();
        if (ctxRealm != null) {
            return ctxRealm;
        }
        return realmId != null ? session.realms().getRealm(realmId) : null;
    }

    private Span currentSpan() {
        TracingProvider tracing = session.getProvider(TracingProvider.class);
        Span span = tracing.getCurrentSpan();
        return (span != null && span.isRecording()) ? span : null;
    }

    private static String detail(Event event, String key) {
        Map<String, String> d = event.getDetails();
        return d != null ? d.get(key) : null;
    }

    private static void setIf(Span span, String key, String value) {
        if (value != null && !value.isBlank()) {
            span.setAttribute(key, value);
        }
    }

    private static String nz(String value) {
        return value != null ? value : "";
    }

    @Override
    public void onEvent(AdminEvent event, boolean includeRepresentation) {
        // not used for login tracing
    }

    @Override
    public void close() {
        // no-op
    }
}
