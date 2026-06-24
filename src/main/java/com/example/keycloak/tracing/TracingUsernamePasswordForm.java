package com.example.keycloak.tracing;

import io.opentelemetry.api.trace.Span;
import org.jboss.logging.Logger;
import org.keycloak.authentication.AuthenticationFlowContext;
import org.keycloak.authentication.authenticators.browser.UsernamePasswordForm;
import org.keycloak.sessions.AuthenticationSessionModel;

import java.time.Instant;

/**
 * Subclass of the built-in username/password authenticator that adds a per-step span.
 *
 * <p>The span's start time is the moment the form was shown (captured in
 * {@link #authenticate}) and its end is when the submission is processed
 * ({@link #action}) — so it measures the user's real think-time on this step, not just
 * server processing. It is parented to the flow-root span via {@link TracingFlow}.
 *
 * <p>The same five-line pattern applies to OTPForm, WebAuthn, consent, etc. — subclass
 * the built-in, wrap authenticate/action. See docs/TRACING_PLAN.md §7.1.
 */
public class TracingUsernamePasswordForm extends UsernamePasswordForm {

    private static final Logger log = Logger.getLogger(TracingUsernamePasswordForm.class);

    static final String STEP_NAME = "username_password";
    private static final String NOTE_START = "tracing.step.start." + STEP_NAME;

    @Override
    public void authenticate(AuthenticationFlowContext context) {
        try {
            context.getAuthenticationSession()
                    .setAuthNote(NOTE_START, Long.toString(Instant.now().toEpochMilli()));
        } catch (RuntimeException e) {
            log.debugf(e, "Could not record step start (ignored)");
        }
        super.authenticate(context);
    }

    @Override
    public void action(AuthenticationFlowContext context) {
        long startMillis = readStart(context);
        try {
            super.action(context);
        } finally {
            emitStepSpan(context, startMillis);
        }
    }

    private long readStart(AuthenticationFlowContext context) {
        try {
            String note = context.getAuthenticationSession().getAuthNote(NOTE_START);
            if (note != null) {
                return Long.parseLong(note);
            }
        } catch (RuntimeException ignored) {
            // fall through
        }
        return Instant.now().toEpochMilli();
    }

    private void emitStepSpan(AuthenticationFlowContext context, long startMillis) {
        try {
            AuthenticationSessionModel authSession = context.getAuthenticationSession();
            String traceId = authSession.getAuthNote(TracingAttributes.NOTE_FLOW_TRACE_ID);
            String spanId = authSession.getAuthNote(TracingAttributes.NOTE_FLOW_SPAN_ID);

            Span step = TracingFlow.childBuilder(
                            context.getSession(), TracingAttributes.SPAN_STEP, traceId, spanId)
                    .setStartTimestamp(Instant.ofEpochMilli(startMillis))
                    .startSpan();

            step.setAttribute(TracingAttributes.ATTR_STEP, STEP_NAME);
            if (authSession.getClient() != null) {
                step.setAttribute(TracingAttributes.ATTR_CLIENT, authSession.getClient().getClientId());
            }
            // Set the subject once the user has been resolved (present even if the
            // password was wrong, absent if the username matched no user).
            if (context.getUser() != null) {
                step.setAttribute(TracingAttributes.ATTR_ENDUSER_ID, context.getUser().getId());
                step.setAttribute(TracingAttributes.ATTR_USERNAME, context.getUser().getUsername());
            }
            step.end();
        } catch (RuntimeException e) {
            log.debugf(e, "Could not emit step span (ignored)");
        }
    }
}
