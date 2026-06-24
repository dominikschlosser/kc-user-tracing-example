# Tracing Keycloak Login & Step-Up Flows with OpenTelemetry

**Audience:** engineers / architects familiar with OIDC. OpenTelemetry is explained from
first principles in §0, so no prior tracing experience is assumed.
**Goal:** make every login and step-up flow — across multiple client apps, multi-step
authentication, and delegated 3rd-party IdPs (bundID) — observable as OpenTelemetry
traces, including who failed, where, and why.

---

## 0. OpenTelemetry in five minutes

Skip to §1 if you already know traces, spans, and `traceparent`.

### The problem it solves

One user action — a login — touches many pieces of work: several HTTP requests, database
queries, an external identity provider, a token exchange. **Logs** tell you *what*
happened in each piece, but not that they belong to the *same* login. **Distributed
tracing** ties them together into one timeline you can read top to bottom.

### Span — one unit of work

A **span** is a single operation with a name, a start and end time (so, a duration), a
status (`OK` / `ERROR`), and a bag of **attributes** (key/value data you attach, e.g.
`enduser.id=alice`, `kc.client_id=demo-app`). It can also carry timestamped **span
events** (e.g. "login.failed"). Think of one span = one row in a timeline.

### Trace — a tree of spans

A **trace** is all the spans for one end-to-end operation, linked into a tree. One **root
span** (the overall request) has **child spans** (the sub-operations), which have their own
children. Rendered, it looks like this:

```
keycloak.login_flow                 [root]   the whole login  (~315 ms)
├─ kc.auth.step  username_password  [OK]   one step — user think-time (269 ms)
├─ kc.idp.callback  bundid          [OK]   excursion to external IdP (42 ms)
└─ kc.login.result  success         [OK]   outcome (1 ms)
```

Indentation shows nesting: the root represents the whole login and the children are its
sub-operations, each with its own duration and status. This is exactly the view you get in
Grafana/Tempo (where durations are drawn as horizontal bars on a time axis).

### How spans know they belong together — the span context

Every span carries a **span context**: a **trace id** (32 hex chars, shared by every span
in the trace) and a **span id** (16 hex chars, unique to that span). A child records its
parent's span id, so the backend can rebuild the tree. Same `trace_id` ⇒ same trace.

### Crossing a boundary — context propagation and `traceparent`

Within one process the SDK passes the context implicitly. To continue the *same* trace in
**another** service, the caller must send the context over the wire. The standard
(W3C Trace Context) puts it in an HTTP header:

```
traceparent: 00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01
             ┬  ╰──────────────┴───────────────╯ ╰──────┴───────╯ ┬
          version          trace id                  span id    flags
```

(`version` = `00`; `flags` = `01` meaning sampled.)

The receiving service reads `traceparent`, creates its spans as children of that context,
and the two services' spans land in **one** trace. **This is the linchpin of the whole
design:** server-to-server calls forward `traceparent` automatically, but a **browser
redirect does not** — the browser starts a fresh navigation and sends no such header. That
single fact is why §1 splits the world into back-channel (auto-connected) and front-channel
(must be correlated by hand).

### Sampling

Tracing everything is expensive, so a **sampler** decides which traces to keep
(e.g. "10% of traffic", or "always"). Relevant later: we keep **100% of auth flows** so no
individual login is lost (§10a).

### The pipeline

```
app / Keycloak  ──OTLP──►  Tempo / Jaeger  ──►  Grafana
 (makes spans)             (stores traces)      (view)
```

(An OpenTelemetry **Collector** can sit between the apps and the backend for batching,
redaction, or routing — optional, and we don't use one here.)

Apps and Keycloak create spans and **export** them (over the OTLP protocol) to a trace
**backend** (Tempo or Jaeger), which Grafana queries. A **Collector** in the middle is
optional (batching, redaction, routing) — we don't need one. Metrics (counts, rates) are a
separate signal that goes to **Prometheus**; traces and metrics meet again in Grafana.

That's the whole vocabulary the rest of this document uses: **span**, **trace**, **trace
id / span id**, **attributes**, **status**, **`traceparent`/propagation**, **sampling**,
**exporter/backend**.

---

## 1. Executive summary

A login in our system is **not one HTTP request** and **not one system**. It is a
sequence of browser requests (username/password → TOTP → passkey → consent → …),
optionally bounced out to an external IdP (bundID), initiated by one of several
client apps, and finished by a back-channel token exchange.

OpenTelemetry connects work by propagating a `traceparent` header. That works for
**server-to-server** hops but **not across browser redirects** — the browser drops all
headers on a top-level navigation. So the design splits cleanly:

| Boundary | Example | Trace mechanism |
|---|---|---|
| **Back-channel** (server→server) | app→KC token call, KC→bundID token call | **Automatic** `traceparent` propagation |
| **Front-channel** (browser redirect) | app→KC login, KC→bundID, KC→app callback | **Correlation** by opaque id + **self-propagated** flow context |

We deliver three layers of telemetry:

1. **Native Keycloak spans** (config only) — one span per HTTP request, plus DB, LDAP,
   and outgoing IdP-brokerage calls.
2. **Step spans** (extension) — one span per authenticator step, stitched into a single
   per-flow trace, so a login renders as a tree of its steps.
3. **Outcome enrichment** (extension) — user id, client id, error reason, `sid`, `acr`,
   and IdP alias attached to the spans, including the partial-failure states.

The two correlation keys are the ones actually available end-to-end:
**`state`** (opaque, whole) for the front-channel + failures, and **`sid`** (user
session id) for everything after login.

---

## 2. How each requirement is met

| Requirement | Mechanism | Where it shows up |
|---|---|---|
| Multiple client apps, distinct client id | `kc.client_id` on every span; each app is its own OTel `service.name` | filter/group by `kc.client_id` |
| Trace login flows | per-flow trace, step spans as children | one trace tree per login |
| Trace step-up flows | new flow trace tagged `kc.flow.type=step_up` + `kc.login.acr`, tied to original session by `sid` | distinguishable, joinable to the session |
| User id on success | `LOGIN` event → `enduser.id` + `kc.session.sid` | success span |
| User id when "user found, auth failed" | `LOGIN_ERROR` event carries user id for known users → `enduser.id` + `kc.login.error` | failed-login span, still has user |
| User not found | `enduser.id` absent, `kc.username` from details, `kc.login.error=user_not_found` | failed-login span |
| 3rd-party IdP (bundID) visible | front-channel `kc.idp.redirect`/`kc.idp.callback` step spans + native back-channel brokerage span | the bundID excursion is a visible gap + spans |
| Per-step traceability (pw, TOTP, passkey, consent, bundID leave screen) | one `kc.auth.step` span per authenticator execution | each step is its own child span with timing + result |

---

## 3. High-level architecture

```mermaid
flowchart LR
  subgraph Clients["Client applications (each a distinct client_id / service.name)"]
    A1["web-portal"]
    A2["mobile-bff"]
    A3["partner-app"]
  end

  subgraph KC["Keycloak (service.name = keycloak)"]
    KCsrv["Auth flows + native OTel tracing"]
    EXT["Tracing extension<br/>(step spans + outcome enrichment)"]
  end

  IDP["bundID<br/>(external OIDC/SAML IdP)"]

  subgraph Obs["Observability backend"]
    TEMPO["Tempo / Jaeger<br/>(traces)"]
    PROM["Prometheus<br/>(user-event metrics)"]
    GRAF["Grafana<br/>(traces + metrics + exemplars)"]
  end

  A1 & A2 & A3 -- "front-channel redirect (state)" --> KCsrv
  A1 & A2 & A3 -- "back-channel token call (traceparent ✓)" --> KCsrv
  KCsrv -- "front-channel redirect" --> IDP
  IDP -- "callback (code)" --> KCsrv
  KCsrv -- "back-channel token call (traceparent ✓)" --> IDP

  KCsrv --> EXT
  KC -- "OTLP traces" --> TEMPO
  KC -- "scrape /metrics" --> PROM
  TEMPO --> GRAF
  PROM --> GRAF

  A1 & A2 & A3 -- "OTLP traces" --> TEMPO
```

No OpenTelemetry Collector is required: Keycloak and the apps export OTLP straight to
Tempo. Add a Collector later only for fan-out, redaction, or tail-sampling.

---

## 4. Identifier model — what correlates what

```
  front-channel (browser redirect):

    app  ──(state, opaque)──►  Keycloak login flow  ──(state)──►  app callback
                                       │
                            LOGIN event: bridge  state ↔ sid
                                       │
  back-channel (after login):          ▼

    app  ──(sid claim)──►  Keycloak  userinfo / refresh / logout
```

| Identifier | Span attribute | Lifetime | Visible to app? | Role |
|---|---|---|---|---|
| OIDC `state` (whole, opaque) | `kc.login.correlation_id` | one authorize round-trip | yes (app owns it) | front-channel + **failure** key |
| user session id `sid` | `kc.session.sid` | full SSO session | yes (token claim) | post-login key, stable across step-up |
| flow id (authSession id) | `kc.flow.id` | one login/step-up flow | no | groups the steps of one flow |
| user id | `enduser.id` | permanent | yes (`sub`) | who — set whenever Keycloak knows it |
| client id | `kc.client_id` | per request | yes | which app |
| requested LoA | `kc.login.acr` | per flow | yes (`acr_values`) | step-up level |

**`state` is used verbatim and never parsed** — it is the app's opaque token (and its
CSRF defense). We only record it as an attribute and join by exact match.

---

## 5. The OTel span model

### 5.1 One trace per flow — how steps are stitched

Each authentication step is a separate browser request, so the steps do not share a
trace automatically. We stitch them with a **flow context self-propagated through the
authentication session**:

1. On the **first** request of a flow, the `TracingCorrelationAuthenticator` starts a
   root span `keycloak.login_flow`, serializes its `SpanContext` to a W3C `traceparent`,
   and stores it as an auth-session note (`tracing.flow_context`).
2. On **every** request (including later steps), each `kc.auth.step` span is created as a
   **child of that stored context** → all steps share one `trace_id` and hang under the
   one root.
3. On flow completion, the event listener attaches the outcome (`sid`, `enduser.id`,
   error) to the result.

Because the live root `Span` object cannot cross requests, the root is finalized in the
first request; child step spans in later requests reference it by context. The resulting
**trace spans the whole flow** (earliest step start → latest step end). See
§9 for the one cosmetic caveat and the simpler fallback.

### 5.2 Span tree — successful multi-step login (with bundID)

```
login_flow   client=web-portal  flow=browser_login
│
├─ kc.auth.step  username_password   [OK]   enduser.id set once user resolved
├─ kc.auth.step  otp                 [OK]
├─ kc.auth.step  webauthn (passkey)  [OK]
│
├─ kc.idp.redirect  bundid           [OK]   front-channel out; ends at redirect
│      ⋯ user on bundID — the "leave screen" ⋯
├─ kc.idp.callback  bundid           [OK]
│   └─ HTTP POST bundid/token        [OK]   native back-channel span
│
├─ kc.auth.step  idp_review_profile  [OK]
├─ kc.auth.step  consent             [OK]
└─ kc.login.result  success          [OK]   enduser.id, sid, kc.login.bridge
```

The "bundID leave screen" time is simply the gap between `kc.idp.redirect` ending and
`kc.idp.callback` starting — no instrumentation inside bundID needed.

### 5.3 Span tree — failure where the user IS known (wrong password)

```
login_flow   client=mobile-bff  flow=browser_login
│
├─ kc.auth.step  username_password  [ERROR]   enduser.id=U123  error=invalid_user_credentials
└─ kc.login.result  error           [ERROR]   enduser.id=U123  (no sid — none issued on failure)
```

The user resolved (existing account), so `enduser.id` is present even though auth failed.
Correlation is on `kc.login.correlation_id` (= `state`); there is no `sid`.

### 5.4 Span tree — user not found

```
login_flow
└─ kc.auth.step  username_password  [ERROR]   kc.username=bob  error=user_not_found  (no enduser.id)
```

### 5.5 Span tree — step-up authentication (already logged in, app demands higher LoA)

```
login_flow   client=web-portal  flow=step_up  acr=loa2
│      (kc.session.sid = same session as the original login)
├─ kc.auth.step  conditional_loa  [OK]
├─ kc.auth.step  otp              [OK]
└─ kc.login.result  success       [OK]   kc.login.acr satisfied
```

A step-up is a fresh authorize request (new `state`, new flow trace) that reuses the
existing user session, so the **same `sid`** ties it back to the original login while
`kc.flow.type=step_up` keeps it distinguishable.

---

## 6. Attribute schema

`enduser.*` uses OTel semantic conventions; `kc.*` is our namespace.

| Attribute | Example | On spans | Notes |
|---|---|---|---|
| `service.name` | `web-portal`, `keycloak` | all | one per app; Keycloak is `keycloak` |
| `kc.realm` | `citizens` | all | |
| `kc.client_id` | `web-portal` | all | **per-app dimension** |
| `kc.flow.type` | `browser_login` \| `step_up` \| `reset_credentials` | flow root, result | |
| `kc.flow.id` | `<authSession id>` | all flow spans | groups steps |
| `kc.login.correlation_id` | `<state>` | all flow spans | opaque, whole `state` |
| `kc.session.sid` | `<user session id>` | result (success) | post-login key |
| `enduser.id` | `U123` | any span once user resolved | set on success **and** known-user failures |
| `kc.username` | `bob` | step, result | from event details (esp. when no user id) |
| `kc.login.acr` | `urn:…:loa2` | flow root, result | requested/achieved LoA |
| `kc.auth.step` | `username_password`, `otp`, `webauthn`, `consent` | step | = authenticator id |
| `kc.auth.step.result` | `success` \| `failed` \| `attempted` | step | |
| `kc.login.error` | `invalid_user_credentials`, `user_not_found`, `user_temporarily_disabled` | step, result | sets span status ERROR |
| `kc.idp.alias` | `bundid` | idp.redirect/callback | which external IdP |
| `kc.idp.type` | `oidc` \| `saml` | idp.redirect/callback | |
| `peer.service` | `bundid` | native brokerage span | back-channel target |

Span **status**: `OK` on success, `ERROR` (with the error code as description) on any
failed step or failed flow.

---

## 7. Component design

```mermaid
flowchart TB
  subgraph cfg["1. Native tracing (config only)"]
    N["--tracing-enabled=true<br/>OTLP → Tempo<br/>--event-metrics-user-enabled=true → Prometheus"]
  end
  subgraph ext["2. Extension (SPI plugin JAR)"]
    AUTH["TracingCorrelationAuthenticator<br/>• capture state → correlation_id<br/>• start flow root span, store context in authSession<br/>• tag client_id, realm, acr"]
    STEP["TracingStepAuthenticator wrapper / sub-flow markers<br/>• one kc.auth.step span per execution<br/>• child of stored flow context<br/>• tag step result, enduser.id when known"]
    IDP["IdP brokerage hooks<br/>• kc.idp.redirect on outbound<br/>• kc.idp.callback on return"]
    EVT["TracingEventListenerProvider<br/>• LOGIN → bridge state ↔ sid, enduser.id<br/>• LOGIN_ERROR → ERROR + reason + enduser.id if known<br/>• IDENTITY_PROVIDER_* → idp attributes"]
  end
  N --> ext
```

**Mapping to the existing repo:** the `TracingCorrelationAuthenticator` and
`TracingEventListenerProvider` already exist (capture `state`, bridge `state ↔ sid`,
flag failures). This plan adds: the **flow-root span + context propagation**, the
**per-step span** instrumentation, **IdP redirect/callback** spans, and **`enduser.id`**
on the known-user failure path. See §10 for phasing.

### 7.1 Step-span instrumentation (sketch)

Keycloak runs each step as an `Authenticator`. We capture per-step spans without
rewriting the built-in authenticators by wrapping execution in the flow context:

```java
// inside each instrumented step (or a generic wrapper authenticator)
TracingProvider tracing = session.getProvider(TracingProvider.class);
Context flowCtx = restoreFlowContext(authSession);          // from stored traceparent note
Span step = tracing.getTracer("keycloak-login")
        .spanBuilder("kc.auth.step")
        .setParent(flowCtx)                                  // child of the flow root
        .setAttribute("kc.auth.step", "username_password")
        .setAttribute("kc.client_id", authSession.getClient().getClientId())
        .startSpan();
try (Scope s = step.makeCurrent()) {
    // ... the actual authenticator step runs ...
    if (resolvedUser != null) step.setAttribute("enduser.id", resolvedUser.getId());
    step.setAttribute("kc.auth.step.result", outcome);       // success | failed | attempted
    if (failed) step.setStatus(StatusCode.ERROR, errorCode);
} finally {
    step.end();
}
```

### 7.2 Capturing the bundID excursion

```java
// when Keycloak redirects out to bundID (IDENTITY_PROVIDER_LOGIN start)
Span redirect = startChildOfFlow("kc.idp.redirect")
        .setAttribute("kc.idp.alias", "bundid")
        .setAttribute("kc.idp.type", "oidc")
        .startSpan();
redirect.end();   // ends at the moment we hand off to the browser

// on return (IDENTITY_PROVIDER_FIRST_LOGIN / brokered login), a kc.idp.callback span;
// the KC→bundID /token call is already a NATIVE outgoing-HTTP brokerage span under it.
```

---

## 8. Sequence — delegated login via bundID

```mermaid
sequenceDiagram
    autonumber
    participant App as web-portal (OTel)
    participant KC as Keycloak (OTel + ext)
    participant BID as bundID (external)
    participant T as Tempo

    App->>App: span "login.start", generate state
    App->>KC: 302 authorize?state=… (front-channel, no traceparent)
    Note over KC: start flow root span, store ctx in authSession<br/>correlation_id = state, client_id = web-portal
    KC->>KC: kc.auth.step username_password (ERROR/OK, enduser.id)
    KC->>KC: kc.idp.redirect bundid
    KC-->>BID: 302 to bundID (front-channel)
    Note over BID: user on bundID "leave screen" (gap in trace)
    BID-->>KC: 302 callback?code=… (front-channel)
    KC->>KC: kc.idp.callback bundid
    KC->>BID: POST /token (back-channel, traceparent ✓) → native brokerage span
    KC->>KC: kc.auth.step consent (OK)
    Note over KC: LOGIN event → bridge state↔sid, enduser.id
    KC-->>App: 302 callback?code=&state=…
    App->>KC: POST /token (back-channel, traceparent ✓)
    Note over App,KC: this hop is ONE connected trace (headers cross)
    App->>App: read sid claim → kc.session.sid
    KC->>T: OTLP (flow trace)
    App->>T: OTLP (app trace, joined by correlation_id then sid)
```

---

## 9. Limitations & honest caveats (state these in the talk)

- **No single auto-propagated trace across the browser.** Front-channel hops are
  correlated (by `state`) and visually linkable, not natively parented. The token
  half *is* one connected trace.
- **Flow-root span timing.** The root is finalized in the first request; later step
  spans reference it across requests. The trace spans the whole flow, but the root
  bar's *self*-duration reflects the first request only. If a perfectly-sized root bar
  matters for the demo, derive it in a Collector, or use the simpler fallback below.
- **Fallback model (less infra, less pretty):** skip stitching — emit each step as its
  own short trace, all carrying `kc.flow.id` + `kc.login.correlation_id`. You lose the
  single tree but keep every step queryable as a group. Recommended if cross-request
  context propagation is deemed too invasive.
- **bundID internals are invisible.** We see the *excursion* (redirect→callback gap) and
  the back-channel token call, never bundID's own pages — it isn't our system.
- **Cardinality.** `enduser.id` / `kc.session.sid` on spans are high-cardinality — fine
  for traces (sampled, not indexed as metric labels), but never promote them to metric
  labels. Keep metric dimensions to realm/client/idp/error.
- **PII.** `enduser.id`, `kc.username`, IP are personal data. Sample, set retention, and
  redact per policy (a Collector `attributes` processor is the redaction point).

---

## 10. Implementation plan

| Phase | Deliverable | Status | Value |
|---|---|---|---|
| **0** | Enable native tracing + user-event metrics; wire Tempo + Grafana to existing Prometheus | ✅ config (docker-compose) | request/DB/LDAP/brokerage spans + failure-rate metrics |
| **1** | Event listener: `state↔sid` bridge, `enduser.id` (success + known-user failure), error status | ✅ implemented | failing logins with user + reason; per-client attribute |
| **2** | Correlation authenticator: flow-root span + context stored in auth/user session | ✅ implemented (`TracingCorrelationAuthenticator` + `TracingFlow`) | one trace per flow |
| **3** | Per-step spans (`kc.auth.step`) — username/password proven; OTP/passkey/consent follow the same subclass pattern | ✅ pw done (`TracingUsernamePasswordForm`); ⬜ others | step-level think-time & drop-off |
| **4** | IdP callback span (`kc.idp.callback`, alias=bundid) | ✅ implemented (event-driven) | delegated-login visibility |
| **5** | Step-up flow tagging (`kc.flow.type=step_up`, `kc.login.acr`) | ✅ heuristic (acr present) | step-up traceable & joined by sid |
| **6** | Grafana dashboards + TraceQL saved queries; sampling (§10a) & PII policy | ⬜ next | presentable, production-ready |

---

## 10a. Forensic lookup — "find a login by client + user + rough time"

A common support request: *"user U123 on web-portal couldn't log in around 09:40 — what
happened?"* This design supports it directly, **provided sampling and retention are set
for it**:

```
# canonical: one span per login. kc.login.result is the single per-login record.
{ name = "kc.login.result" && span.enduser.id = "U123" }

# equivalent broad form (client_id + enduser.id co-locate only on kc.login.result)
{ span.kc.client_id = "web-portal" && span.enduser.id = "U123" }
```

A login is still a **tree of many spans** — the flow root, one `kc.auth.step` per
authenticator (username/password, OTP, passkey, consent…), optional IdP spans, and the
result. `kc.login.result` is simply the **single outcome node** of that tree, emitted once
per login, so it is the right span to *list/count logins by* without the same login
appearing several times. Open a result row and you see its whole multi-step tree. The
per-step spans are untouched — query them directly, e.g.
`{ span.kc.auth.step = "otp" && span.kc.auth.step.result = "failed" }`.
…run over a time window around 09:40. The match returns the whole flow trace, so you see
every step, the failing one, and the error reason.

**This only works if the trace was kept.** Two non-negotiable settings:

- **Do not ratio-sample auth flows.** Sample login / step-up traces at **100%**, or
  tail-sample to keep **all errors** plus a fraction of successes. Generic
  `traceidratio=0.1` would drop ~90% of specific logins — fatal for per-user forensics.
  Auth volume is low relative to general traffic, so 100% is affordable.
- **Mind retention.** Traces answer "today / this week". For older incidents use the
  durable **Keycloak event store** (persisted login events) or your SIEM — traces are
  the rich, short-lived layer, not the system of record.
- **At scale**, declare `kc.client_id` and `enduser.id` as Tempo *dedicated attribute
  columns* so the lookup is indexed, not a full scan.

Note the asymmetry: a **known-user** failure carries `enduser.id` (findable by user); a
**user-not-found** attempt has no user id (by definition) — find those by `kc.username`
or by client + time instead.

## 11. What you see in Grafana (sample TraceQL)

```
# all failed logins, with the user when known
{ span.kc.login.error != "" }

# a specific user's journey (success + failures), across apps
{ span.enduser.id = "U123" }

# step-up flows for one client that needed TOTP
{ span.kc.client_id = "web-portal" && span.kc.flow.type = "step_up" && span.kc.auth.step = "otp" }

# every login that bounced through bundID
{ span.kc.idp.alias = "bundid" }

# slow logins (whole flow > 30s — likely stuck on the bundID leave screen)
{ name = "keycloak.login_flow" } | select(duration) | duration > 30s
```

Pair with the `user-event-metrics` counters in Prometheus (login / login_error by
realm/client/idp) and use **exemplars** to jump from a failure-rate spike straight to an
example failing trace.

---

## 12. One-line summary for the slide

> *We trace each login as an OTel trace: native request/DB/IdP spans for free, a
> per-flow tree of authentication steps from a Keycloak extension, enriched with user,
> client, error, and IdP — correlated across the browser boundary by the opaque `state`
> and, after login, by the session `sid`.*
