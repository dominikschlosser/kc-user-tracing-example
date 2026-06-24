package com.example.keycloak.tracing;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanBuilder;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.context.Context;
import org.keycloak.models.KeycloakSession;
import org.keycloak.tracing.TracingProvider;

/**
 * The stitching mechanism. A login flow spans several browser requests that do NOT
 * share a trace automatically. We:
 *
 * <ol>
 *   <li>start a flow-root span on the first request and store its trace/span ids on the
 *       authentication session (and user session), then</li>
 *   <li>create every later span (steps, IdP excursion, result) as a CHILD of that stored
 *       context — so all spans of one flow share a single {@code trace_id}.</li>
 * </ol>
 *
 * The live root {@link Span} cannot cross requests, so it is ended in the first request;
 * children in later requests reference it by context. The resulting trace spans the whole
 * flow (see the timing caveat in docs/TRACING_PLAN.md §9).
 */
public final class TracingFlow {

    private TracingFlow() {
    }

    static SpanBuilder builder(KeycloakSession session, String spanName) {
        return session.getProvider(TracingProvider.class)
                .getTracer(TracingAttributes.TRACER_NAME)
                .spanBuilder(spanName);
    }

    /** Start the flow-root span. Caller stores {@link Span#getSpanContext()} ids and ends it. */
    static Span startFlowRoot(KeycloakSession session) {
        return builder(session, TracingAttributes.SPAN_FLOW_ROOT)
                .setSpanKind(SpanKind.SERVER)
                .startSpan();
    }

    /** Rebuild the flow-root context from stored ids, or null if none/invalid. */
    static Context parentContext(String traceId, String spanId) {
        if (isBlank(traceId) || isBlank(spanId)) {
            return null;
        }
        SpanContext sc = SpanContext.createFromRemoteParent(
                traceId, spanId, TraceFlags.getSampled(), TraceState.getDefault());
        if (!sc.isValid()) {
            return null;
        }
        return Context.root().with(Span.wrap(sc));
    }

    /**
     * A span builder parented to the stored flow root. If the flow context is missing
     * (e.g. the correlation step was not in the flow), it falls back to a new root span
     * so instrumentation still produces something useful.
     */
    static SpanBuilder childBuilder(KeycloakSession session, String spanName, String traceId, String spanId) {
        SpanBuilder b = builder(session, spanName);
        Context parent = parentContext(traceId, spanId);
        if (parent != null) {
            b.setParent(parent);
        }
        return b;
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
