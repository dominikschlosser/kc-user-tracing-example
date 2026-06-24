# Demo — queries and expected results

Verified against a clean run. Reproduce the dataset, then run the queries in Grafana →
Explore → **Tempo** → **TraceQL** tab (time range **Last 15 minutes**).

## 1. The dataset (5 logins)

```bash
# 3 browser logins (run the real flow → produce keycloak.login_flow trees)
#   login-ok      alice/alice   → success
#   login-failpw  alice/WRONG   → fail, known user
#   login-nouser  bob/secret    → fail, user not found
# 2 direct-grant logins (fast, no browser)
#   alice/alice   → success
#   alice/WRONG   → fail, known user
```

Generated: **2 success, 3 failures**; **4 are alice**, 1 is bob.
(alice's user id in this realm: `794bcaca-5e36-4a3a-82e1-8f78bbdc632f`.)

## 2. Queries and expected results

| # | TraceQL | Result | Shows |
|---|---|---:|---|
| 1 | `{ name = "kc.login.result" }` | **5** | every login, one row each (the canonical outcome span) |
| 2 | `{ span.kc.event.type = "LOGIN" }` | **2** | successful logins only |
| 3 | `{ name = "kc.login.result" && span.kc.login.error != "" }` | **3** | failed logins, with the reason |
| 4 | `{ span.kc.client_id = "demo-app" && span.enduser.id = "794b…" }` | **4** | **forensic**: this user on this app (no duplicates) |
| 5 | `{ span.kc.login.error = "invalid_user_credentials" }` | **2** | wrong-password failures (both alice) |
| 6 | `{ span.kc.login.error = "user_not_found" }` | **1** | unknown user (bob) |
| 7 | `{ name = "keycloak.login_flow" }` | **3** | the stitched browser-login trees (direct grants excluded) |
| 8 | `{ span.kc.auth.step = "username_password" }` | **3** | the per-step span (browser logins) — timing & outcome |
| 9 | `{ span.kc.auth.step.result = "failed" }` | **2** | steps that failed (the 2 browser failures) |
| 10 | `{ span.kc.login.correlation_id = "login-ok" }` | **1** | one specific login by its opaque `state` |

Suggested live order: **1** (everything) → **7** then open a tree (the multi-step story) →
**3** then open a failure (red span + reason) → **4** (the forensic "support ticket" lookup).

## 3. Notes / gotchas

- **Always wrap queries in `{ }`** and set a **time range** that covers the run, or Tempo
  returns nothing.
- **List logins via `name = "kc.login.result"`** — it is emitted exactly once per login, so
  you get one row per login. A login is still a *tree* of spans (flow root + one
  `kc.auth.step` per authenticator + result); open a row to see it. Bare attribute queries
  like `{ span.kc.username = "bob" }` can match the step span *and* the result span, so they
  may show a login more than once — scope with the span name when you want a clean list,
  e.g. `{ name = "kc.login.result" && span.kc.username = "bob" }`.
- **Direct-grant logins** have no `keycloak.login_flow` tree or `kc.auth.step` (those come
  from the browser flow), but they still produce a `kc.login.result` span — so queries 1–6
  count them, queries 7–8 do not.
- **A failed browser login** keeps its `kc.auth.step` (ERROR) in the flow tree, while its
  `kc.login.result` span lands in the credential POST request's trace (no user session
  exists yet to stitch it back). Both are tagged with the same `kc.login.correlation_id`.

## 4. Regenerate the dataset

```bash
docker compose up -d --force-recreate tempo     # wipe trace DB
# (browser logins via the helper in this session, or the account console at
#  http://localhost:8080/realms/demo/account, alice/alice)
curl -s -o /dev/null -d client_id=demo-app -d grant_type=password \
  -d username=alice -d password=alice \
  http://localhost:8080/realms/demo/protocol/openid-connect/token   # a direct-grant success
```
