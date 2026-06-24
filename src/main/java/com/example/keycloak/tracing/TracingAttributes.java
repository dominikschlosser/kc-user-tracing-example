package com.example.keycloak.tracing;

/**
 * Shared constants: OTel span/tracer names, attribute keys, Keycloak note keys, and the
 * OIDC parameters we read. {@code state} is used as an opaque whole value, never parsed.
 */
public final class TracingAttributes {

    private TracingAttributes() {
    }

    /** Tracer (instrumentation scope) name for all spans this extension creates. */
    public static final String TRACER_NAME = "keycloak-login-tracing";

    // --- span names ---
    public static final String SPAN_FLOW_ROOT = "keycloak.login_flow";
    public static final String SPAN_STEP = "kc.auth.step";
    public static final String SPAN_IDP_CALLBACK = "kc.idp.callback";
    public static final String SPAN_RESULT = "kc.login.result";

    // --- OIDC request parameters (fixed by spec) ---
    /**
     * The OIDC {@code state}: the app's opaque token, round-tripped unchanged. The only
     * value shared between app and Keycloak during the front-channel login, so we use it
     * as the correlation id — recorded verbatim, never parsed or interpreted.
     */
    public static final String STATE_PARAM = "state";
    public static final String ACR_VALUES_PARAM = "acr_values";

    // --- Keycloak note keys (auth-session and user-session) ---
    public static final String NOTE_CORRELATION_ID = "tracing.correlation_id";
    /** Trace/span ids of the flow-root span, so later requests/events re-parent to it. */
    public static final String NOTE_FLOW_TRACE_ID = "tracing.flow.trace_id";
    public static final String NOTE_FLOW_SPAN_ID = "tracing.flow.span_id";

    // --- Span attribute keys ---
    // enduser.id is the OTel semantic-convention key for the authenticated subject.
    public static final String ATTR_ENDUSER_ID = "enduser.id";

    // kc.* is our own namespace.
    public static final String ATTR_CORRELATION_ID = "kc.login.correlation_id";
    public static final String ATTR_SID = "kc.session.sid";
    public static final String ATTR_FLOW_TYPE = "kc.flow.type";
    public static final String ATTR_FLOW_ID = "kc.flow.id";
    public static final String ATTR_EVENT_TYPE = "kc.event.type";
    public static final String ATTR_REALM = "kc.realm";
    public static final String ATTR_REALM_ID = "kc.realm_id";
    public static final String ATTR_CLIENT = "kc.client_id";
    public static final String ATTR_USERNAME = "kc.username";
    public static final String ATTR_IP = "kc.ip";
    public static final String ATTR_ERROR = "kc.login.error";
    public static final String ATTR_ACR = "kc.login.acr";
    public static final String ATTR_AUTH_METHOD = "kc.auth_method";
    public static final String ATTR_IDP = "kc.identity_provider";
    public static final String ATTR_STEP = "kc.auth.step";
    public static final String ATTR_STEP_RESULT = "kc.auth.step.result";
    public static final String ATTR_IDP_ALIAS = "kc.idp.alias";

    // --- flow type values ---
    public static final String FLOW_BROWSER_LOGIN = "browser_login";
    public static final String FLOW_STEP_UP = "step_up";
}
