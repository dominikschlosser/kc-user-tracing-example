package com.example.keycloak.tracing;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import org.jboss.logging.Logger;
import org.keycloak.authentication.AuthenticationFlowContext;
import org.keycloak.authentication.Authenticator;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import org.keycloak.models.UserModel;
import org.keycloak.sessions.AuthenticationSessionModel;

import java.util.UUID;

/**
 * First (REQUIRED) execution of the browser / step-up flow. Does no authentication; it
 * opens the per-flow trace and stores the context the rest of the flow re-parents to.
 *
 * <p>Responsibilities:
 * <ul>
 *   <li>Resolve a correlation id from the opaque OIDC {@code state} (or mint one).</li>
 *   <li>Start the {@code keycloak.login_flow} root span and persist its trace/span ids
 *       on the auth session (failure path) and user session (success path).</li>
 *   <li>Tag the root with realm, client, flow type, acr, and correlation id.</li>
 * </ul>
 */
public class TracingCorrelationAuthenticator implements Authenticator {

    private static final Logger log = Logger.getLogger(TracingCorrelationAuthenticator.class);

    @Override
    public void authenticate(AuthenticationFlowContext context) {
        try {
            openFlow(context);
        } catch (RuntimeException e) {
            // Tracing must never break login.
            log.debugf(e, "Tracing correlation authenticator failed (ignored)");
        }
        context.success();
    }

    private void openFlow(AuthenticationFlowContext context) {
        KeycloakSession session = context.getSession();
        AuthenticationSessionModel authSession = context.getAuthenticationSession();

        String correlationId = resolveCorrelationId(authSession);
        String flowType = resolveFlowType(authSession);

        // Correlation id: auth note (survives failure) + user-session note (lands on the session).
        authSession.setAuthNote(TracingAttributes.NOTE_CORRELATION_ID, correlationId);
        authSession.setUserSessionNote(TracingAttributes.NOTE_CORRELATION_ID, correlationId);

        Span root = TracingFlow.startFlowRoot(session);
        try {
            SpanContext sc = root.getSpanContext();
            // Persist the root ids so later requests/events parent their spans to this trace.
            storeNote(authSession, TracingAttributes.NOTE_FLOW_TRACE_ID, sc.getTraceId());
            storeNote(authSession, TracingAttributes.NOTE_FLOW_SPAN_ID, sc.getSpanId());

            if (root.isRecording()) {
                root.setAttribute(TracingAttributes.ATTR_CORRELATION_ID, correlationId);
                root.setAttribute(TracingAttributes.ATTR_REALM, context.getRealm().getName());
                root.setAttribute(TracingAttributes.ATTR_FLOW_TYPE, flowType);
                root.setAttribute(TracingAttributes.ATTR_FLOW_ID, authSession.getParentSession().getId());
                if (authSession.getClient() != null) {
                    root.setAttribute(TracingAttributes.ATTR_CLIENT, authSession.getClient().getClientId());
                }
                String acr = authSession.getClientNote(TracingAttributes.ACR_VALUES_PARAM);
                if (acr != null && !acr.isBlank()) {
                    root.setAttribute(TracingAttributes.ATTR_ACR, acr);
                }
                root.addEvent("kc.login.flow_started");
            }
        } finally {
            // Root ends here; later step/result spans reference it across requests.
            root.end();
        }
    }

    private static void storeNote(AuthenticationSessionModel authSession, String key, String value) {
        authSession.setAuthNote(key, value);
        authSession.setUserSessionNote(key, value);
    }

    /** Whole opaque {@code state}; reuse a prior id on re-entry; else mint one. */
    private String resolveCorrelationId(AuthenticationSessionModel authSession) {
        String state = authSession.getClientNote(TracingAttributes.STATE_PARAM);
        if (state != null && !state.isBlank()) {
            return state;
        }
        String existing = authSession.getAuthNote(TracingAttributes.NOTE_CORRELATION_ID);
        if (existing != null && !existing.isBlank()) {
            return existing;
        }
        return "gen-" + UUID.randomUUID();
    }

    /**
     * Heuristic: a request that asks for a specific LoA via {@code acr_values} is treated
     * as a step-up. NOTE: an initial login may also request an acr; precise detection
     * would additionally check for an existing authenticated SSO session. Kept simple
     * for the sample — see docs/TRACING_PLAN.md §9.
     */
    private String resolveFlowType(AuthenticationSessionModel authSession) {
        String acr = authSession.getClientNote(TracingAttributes.ACR_VALUES_PARAM);
        return (acr != null && !acr.isBlank())
                ? TracingAttributes.FLOW_STEP_UP
                : TracingAttributes.FLOW_BROWSER_LOGIN;
    }

    @Override
    public void action(AuthenticationFlowContext context) {
        context.success();
    }

    @Override
    public boolean requiresUser() {
        return false;
    }

    @Override
    public boolean configuredFor(KeycloakSession session, RealmModel realm, UserModel user) {
        return true;
    }

    @Override
    public void setRequiredActions(KeycloakSession session, RealmModel realm, UserModel user) {
        // no-op
    }

    @Override
    public void close() {
        // no-op
    }
}
