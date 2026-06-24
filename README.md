# Keycloak Login Tracing Extension

OpenTelemetry tracing for the **whole SSO login journey** — across your apps,
central Keycloak, and step-up authentication — correlated by the two identifiers
that are actually available end to end:

- **`state`** (OIDC) → the correlation id for the **front-channel login** (the only
  value shared between app and Keycloak during the redirect, and the only one that
  exists for **failed** logins).
- **`sid`** (user session id) → the durable key for **everything after login**,
  which the app receives in its tokens.

The extension bridges the two so a single query reconstructs the journey.

## Why this shape

A browser redirect (app → Keycloak → app) does **not** carry the W3C `traceparent`
header, so the login cannot be one auto-propagated trace. Back-channel calls (token
exchange, userinfo, logout) **do** propagate and connect automatically. So:

| Boundary | Mechanism |
|---|---|
| app → token endpoint (back-channel) | automatic — Keycloak/Quarkus extracts `traceparent` |
| app → login → step-up → app (front-channel) | **this extension**: correlate on `state`, bridge to `sid`, optional span link |

## What the extension does

- **`TracingCorrelationAuthenticator`** — a pass-through step at the start of the
  browser flow. Reads `state`, stores it on the auth session (failure path) and user
  session (success path), and tags the live request span.
- **`TracingEventListenerProvider`** — on `LOGIN`, emits a `kc.login.bridge` span
  event tying `state` ↔ `sid`; on `LOGIN_ERROR`, marks the span `ERROR` with the
  exact reason (`invalid_user_credentials`, `user_temporarily_disabled`, …).

`state` is treated as a **whole opaque value** — the app's own token. We record it
verbatim as `kc.login.correlation_id` and never parse or interpret it.

## Local demo — start it and see login traces in Grafana

Everything is pre-wired: tracing is on, the `tracing-events` listener is enabled in the
imported **demo** realm, and there's a user (`alice`/`alice`) and a `demo-app` client.

### 1. Start

```bash
mvn -q clean package        # builds target/keycloak-tracing-extension.jar (mounted into Keycloak)
docker compose up -d
# wait ~30s for Keycloak to import the realm and come up
```

| Service | URL | Notes |
|---|---|---|
| Keycloak admin | http://localhost:8080 | admin / admin |
| Grafana | http://localhost:3000 | anonymous, Tempo pre-wired |
| Keycloak metrics | http://localhost:9000/metrics | for your Prometheus |

### 2. Generate some logins

**Fastest — direct grant (no browser), incl. a *failing* login with the user attached:**

```bash
# successful login  -> LOGIN event  -> OK span, enduser.id set
curl -s -o /dev/null -w "ok=%{http_code}\n" \
  -d client_id=demo-app -d grant_type=password \
  -d username=alice -d password=alice \
  http://localhost:8080/realms/demo/protocol/openid-connect/token

# wrong password (alice exists) -> LOGIN_ERROR -> ERROR span, STILL has enduser.id
curl -s -o /dev/null -w "fail=%{http_code}\n" \
  -d client_id=demo-app -d grant_type=password \
  -d username=alice -d password=WRONG \
  http://localhost:8080/realms/demo/protocol/openid-connect/token

# unknown user -> LOGIN_ERROR user_not_found -> no enduser.id, kc.username="bob"
curl -s -o /dev/null -w "nouser=%{http_code}\n" \
  -d client_id=demo-app -d grant_type=password \
  -d username=bob -d password=x \
  http://localhost:8080/realms/demo/protocol/openid-connect/token
```

**Full browser flow (multi-step):** open
http://localhost:8080/realms/demo/account → Sign in → `alice` / `alice`.

### 3. See the traces

Grafana → **Explore** → datasource **Tempo** → **TraceQL**. Give Tempo a few seconds to
ingest, then try:

```
{ span.kc.event.type = "LOGIN" }          # successful logins
{ span.kc.login.error != "" }             # failed logins (with enduser.id when user is known)
{ span.enduser.id != "" }                  # everything tied to a resolved user
{ resource.service.name = "keycloak" }     # all Keycloak spans (native + ours)
```

Open a result to see the span, its `kc.*` / `enduser.id` attributes, and (for the browser
flow) the native request/DB spans. Failed-login spans show as **errored** with the reason.

> Out of the box you already get: native request/DB spans, plus our `kc.login.result`
> spans enriched with client, user, error, and the `state↔sid` bridge. The single
> **stitched flow tree** with per-step spans needs the optional flow config below.

### 4. (Optional) Stitched flow tree + per-step spans

To get one trace per login with step children, bind the custom flow once:

1. Admin → realm **demo** → Authentication → duplicate the **browser** flow.
2. Add execution **Tracing Correlation** → **REQUIRED** → move to the **top**
   (this opens the `keycloak.login_flow` root span).
3. Replace the **Username Password Form** execution with **Username Password Form
   (traced)** (per-step think-time span). Same pattern extends to OTP / WebAuthn /
   consent — see `docs/TRACING_PLAN.md` §7.1.
4. Bind the duplicated flow as the realm **Browser Flow**, then log in again via the
   account console and query `{ name = "keycloak.login_flow" }`.

## App side (the other half)

Your apps own the `state`, so they control correlation. Nothing about `state` changes
— it stays opaque and keeps doing its CSRF job. You only need to **record the same
value you already generate** as a span attribute, on both sides of the redirect:

```java
// app, before redirecting to Keycloak's authorize endpoint
String state = newOpaqueState();                       // your existing CSRF token, unchanged
Span.current().setAttribute("kc.login.correlation_id", state);
// ...append &state=<state> to the authorization request, verify it on callback as usual...

// app, on callback: pull sid from the ID/access token to correlate post-login
String sid = idToken.getClaim("sid");
Span.current().setAttribute("kc.session.sid", sid);
```

Now both the app's trace and Keycloak's trace carry the same `kc.login.correlation_id`
(= the whole `state`) for the login, and the same `kc.session.sid` afterwards. Join in
Tempo by exact match on those attributes.

> Want clickable, navigable span **links** (not just attribute joins) across the
> redirect? That needs real OTel trace context to cross the front-channel, which
> standard W3C propagation does not do. Carry it in a **dedicated** trace-context
> parameter — never overloaded onto the opaque `state`. Ask and I'll add that variant.

## What you get

- **Failing logins:** `ERROR`-status spans tagged with the precise `kc.login.error`,
  correlatable even though no `sid` is ever issued. Aggregate rates come from the
  `user-event-metrics` already enabled in `docker-compose.yaml`.
- **User behavior / step-up:** spans tagged with client, IdP, auth method, `acr`, IP,
  user — filterable per flow, with the bridge linking pre- and post-login activity.
- **Whole journey:** search `kc.login.correlation_id` (front-channel + failures) or
  `kc.session.sid` (post-login, across SSO apps and step-ups).

## Production notes

- Keep **auth flows sampled at 100%** (`always_on`, or tail-sample to retain all errors).
  Ratio-sampling login traces breaks per-user forensic lookup — see
  [docs/TRACING_PLAN.md](docs/TRACING_PLAN.md) §10a. Reserve ratio sampling for
  high-volume non-auth traffic.
- The `idp` / `clientId` metric tags raise cardinality — drop them if you have many
  clients/IdPs.
- Point Keycloak's OTLP at your real Tempo/Jaeger; add an OTel Collector only if you
  need fan-out, redaction, or tail sampling.
