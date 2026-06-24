package com.example.keycloak.tracing;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import org.jboss.logging.Logger;
import org.keycloak.authentication.AuthenticationFlowContext;
import org.keycloak.authentication.FlowStatus;
import org.keycloak.authentication.authenticators.browser.UsernamePasswordForm;
import org.keycloak.models.UserModel;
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

    private String submittedUsername(AuthenticationFlowContext context) {
        try {
            return context.getHttpRequest().getDecodedFormParameters().getFirst("username");
        } catch (RuntimeException e) {
            return null;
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
            // Note: client_id is intentionally NOT set here — it lives on the flow root and
            // the kc.login.result span. Keeping it off the step keeps the forensic query
            // ({ client_id && enduser.id }) resolving to one span (the result) per login.

            // Identify the subject even on failure. On a wrong password Keycloak clears the
            // user from both the context and the auth session, so as a last resort we resolve
            // the submitted username — giving a known-user failure its enduser.id, while an
            // unknown user stays unresolved (id absent, username still shown).
            UserModel user = context.getUser();
            if (user == null) {
                user = authSession.getAuthenticatedUser();
            }
            String submitted = submittedUsername(context);
            if (user == null && submitted != null) {
                user = context.getSession().users().getUserByUsername(context.getRealm(), submitted);
            }
            if (user != null) {
                step.setAttribute(TracingAttributes.ATTR_ENDUSER_ID, user.getId());
                step.setAttribute(TracingAttributes.ATTR_USERNAME, user.getUsername());
            } else if (submitted != null) {
                step.setAttribute(TracingAttributes.ATTR_USERNAME, submitted);
            }

            // Mark the step's outcome so a failed interactive login is visible in the tree.
            FlowStatus status = context.getStatus();
            if (status == FlowStatus.SUCCESS) {
                step.setAttribute(TracingAttributes.ATTR_STEP_RESULT, "success");
            } else {
                step.setAttribute(TracingAttributes.ATTR_STEP_RESULT, "failed");
                step.setStatus(StatusCode.ERROR, status != null ? status.name() : "failed");
            }
            step.end();
        } catch (RuntimeException e) {
            log.debugf(e, "Could not emit step span (ignored)");
        }
    }
}
