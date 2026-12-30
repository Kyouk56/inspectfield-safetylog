# Server-Authoritative Authorization

This document describes the server-side authorization layer added to SafetyLog. It closes
the locally-decided privilege problem: before this change, roles, subscription tier and
the OWNER allowlist all lived on the device, so any user could grant themselves privileges
by editing local storage.

## Architecture

```
Google Credential Manager
        │  verified Google ID token (signature/aud/iss/exp/nonce checked by server)
        ▼
Cloudflare Worker  (server/)
  ├─ verifies the Google ID token against Google JWKS
  ├─ reads role / tier / roster from the KV registry (source of truth)
  └─ issues a short-lived RS256-signed snapshot (default 15 min)
        │  signed JWT
        ▼
Android app
  ├─ verifies the signature with the embedded PUBLIC key (cannot forge)
  ├─ DashboardUiState.role / tier / roster come from the snapshot while authoritative
  │  (verified-owner default fallback & release role preview: see "Client role resolution")
  └─ privileged mutations require connectivity + an unexpired snapshot (fail-closed)
```

The private signing key exists only as a Worker secret. The app embeds only the public
key, so tampering with local preferences can no longer elevate a role or buy a tier.

## What changed in the app

| Concern | Before | After |
|---|---|---|
| Role source | local prefs + hardcoded allowlist + test override | signed snapshot when configured; verified-owner default fallback for allowlisted owner accounts (see "Client role resolution"); release role preview is in-memory and downward-only |
| Tier / entitlement source | local `BillingRepository` prefs | signed snapshot when configured |
| Team roster source | local encrypted prefs | signed snapshot when configured |
| Owner identity | email string comparison on device | verified Google ID token / server-verified email vs `OWNER_EMAILS` on server; client `AUTHORIZED_OWNER_EMAILS` mirrors `OWNER_EMAILS` for the verified-owner fallback only |
| Privileged mutations | UI / ViewModel checks on local role | additionally require online + valid signed snapshot |
| Play purchases | trusted locally | purchase token verified via Play Developer API by server |
| Offline field use | fully local | inspections still fully offline; read-only entitlements honored from the cached snapshot for up to 24h after its expiry, then fall back / re-auth; only privileged changes need connectivity |

If the server is not configured, opt-in test builds (`TestControls.isEnabled`, enabled only for debug builds built with `-PenableTestControls=true` or `SAFETYLOG_ENABLE_TEST_CONTROLS=true`) keep the legacy local behavior. Default debug builds and public release builds with no `AUTH_API_BASE_URL` fail closed:
the app is usable for inspections but no privileged action is possible.

## Deploy the server

See `server/README.md` for the full walkthrough (Node 24+ required). Short version:

```bash
cd server
npm ci
cp wrangler.example.toml wrangler.toml
# create the KV namespace and put its id in wrangler.toml
npm run keys                                   # prints the two base64 key values
npx wrangler secret put SIGNING_KEY_PKCS8_BASE64
npx wrangler secret put SIGNING_KEY_SPKI_BASE64
npx wrangler secret put GOOGLE_SERVICE_ACCOUNT_JSON
npm run deploy
```

Optional Worker `[vars]` tuning (all omitted by default; see `server/wrangler.example.toml`):

| Variable | Default | Effect |
|---|---|---|
| `SNAPSHOT_TTL_SECONDS` | `900` (15 min) | Snapshot lifetime in seconds (clamped 60..86400) |
| `REFRESH_GRACE_SECONDS` | `86400` (24h) | Seconds an expired snapshot can still be exchanged at `/v1/auth/refresh` (clamped 60..604800) |
| `MAX_SESSION_SECONDS` | `2592000` (30 days) | Absolute session lifetime since the original sign-in; `/v1/auth/refresh` rejects older sessions for both Google and email sign-ins (clamped 60..31536000) |
| `AUTH_RATE_LIMIT_MAX` | `20` | Max requests per route per client IP per window — `/v1/auth/email` and `/v1/auth/exchange` each get their own bucket (clamped 1..10000) |
| `AUTH_RATE_LIMIT_WINDOW_SECONDS` | `60` | Fixed rate-limit window in seconds (clamped 10..3600) |
| `PURCHASE_VERIFY_RATE_LIMIT_MAX` | `20` | Max `/v1/purchases/verify` requests per account (email hash) per window — a separate limiter per account, not shared with the auth routes — checked after request validation and before Play is called (clamped 1..10000) |
| `PURCHASE_VERIFY_RATE_LIMIT_WINDOW_SECONDS` | `60` | Fixed rate-limit window in seconds for purchase verification (clamped 10..3600) |
| `ALLOWED_ORIGINS` | unset (`*`) | Optional comma-separated CORS origin allowlist; unset keeps the wildcard for the mobile client (every response, wildcard or allowlisted, carries `Access-Control-Expose-Headers: Retry-After`) |

Both values are build configuration supplied via CLI `-P` properties, environment variables,
or `gradle.properties` (precedence: `-P` > env > `gradle.properties`). Release builds validate
them — `AUTH_API_BASE_URL` must be `https://` and `AUTH_PUBLIC_KEY_SPKI_BASE64` must be an RSA
public key of at least 2048 bits — and fail the build when either is blank or malformed:

```properties
AUTH_API_BASE_URL=https://safetylog-auth.<your-subdomain>.workers.dev
AUTH_PUBLIC_KEY_SPKI_BASE64=<the public key value from npm run keys>
```

Both are compiled into `BuildConfig` and consumed by
`app/src/main/java/com/safetylog/app/util/ServerAuthorization.kt`.

## Bootstrap an OWNER

Owners are defined by the Worker variable `OWNER_EMAILS` (comma-separated verified Google
account emails); the signed snapshot is the authority whenever it is valid. The client keeps
a matching allowlist in `AuthorizationConfig.AUTHORIZED_OWNER_EMAILS` only for the
verified-owner default fallback and release role preview described below — keep both lists
identical: `jdesrosiers88@gmail.com`, `hexenginelabs@gmail.com`.

### Client role resolution (release builds)

- The authoritative signed snapshot wins whenever it is within its TTL / 24h offline grace.
- With no authoritative snapshot (lapsed offline grace, or a session persisted before server
  authority existed), an allowlisted owner email signed in via Google (Credential Manager) or
  server-verified email sign-in (EMAIL provider) defaults to `OWNER`. The verified-owner
  fallback requires a server-configured build (the shipped release always embeds the
  authorization server config); non-server builds fail closed to `USER`, and self-declared
  sandbox/demo/SSO providers never elevate.
- A server-rejected session (`sessionRejected`) fails closed to `USER` and blocks privileged
  mutations until sign-in stores a new snapshot.
- Every other account without an authoritative snapshot falls back to `USER` in release builds
  (local/roster-derived roles never elevate outside opt-in test builds).
- Role preview (Settings → Role Preview / dashboard Role & Permissions): a non-`USER`
  authoritative role may preview any role at or below its own privilege (in-memory,
  downward-only, never escalates; resets on sign-out, account switch, or app restart). Billing
  always authorizes against the authoritative role; team/server mutations are restricted while
  previewing a role that lacks them. The Developer Sandbox (role/tier simulation) stays hidden
  in release.
- Privileged mutations (billing, team roster, OAuth config) still require an unexpired signed
  snapshot AND connectivity. The only exception is local equipment CRUD: a verified owner
  (server configured, session not rejected) may add/edit/delete local assets without a fresh
  snapshot; the Free tier new-asset quota below still applies.

After an OWNER signs in and receives a snapshot, use the admin endpoints to seed roles/entitlements/roster:

```bash
TOKEN="<snapshot JWT returned by /v1/auth/exchange>"

curl -X POST https://<worker>/v1/admin/role \
  -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d '{"email":"manager@company.com","role":"MANAGER"}'

curl -X POST https://<worker>/v1/admin/entitlement \
  -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d '{"email":"manager@company.com","tier":"ENTERPRISE","paymentStatus":"ACTIVE","seats":10}'
```

`OWNER` itself cannot be assigned through the API — it comes only from `OWNER_EMAILS`.

## API contract

| Method | Path | Auth | Purpose |
|---|---|---|---|
| `GET` | `/health` | none | liveness |
| `POST` | `/v1/auth/exchange` | `{idToken, nonce}` (nonce required; raw value or its SHA-256 hex) | verify identity, return signed snapshot (`authTime` set, no `sessionVersion`) |
| `POST` | `/v1/auth/email` | `{email, password}` | verify PBKDF2 inspector credential, return signed snapshot (`authTime` + `sessionVersion`) |
| `POST` | `/v1/auth/refresh` | snapshot bearer | re-read registry, issue fresh snapshot; carries `authTime`/`sessionVersion` unchanged |
| `GET` | `/v1/me` | snapshot bearer | decoded authoritative claims |
| `POST` | `/v1/admin/credential` | OWNER snapshot | `{email, password, role}` — create/replace an inspector login (min 12 chars, never OWNER); replacing bumps `sessionVersion`, invalidating old snapshots on every authenticated route (`401 Session revoked`) |
| `DELETE` | `/v1/admin/credential` | OWNER snapshot | `{email}` — revoke an inspector login and write a monotonic credential-revocation marker (`revoked:<emailHash>`), so every snapshot previously issued for that email (email- and Google-subject) is rejected immediately on every route (`401 account_deleted`) |
| `POST` | `/v1/admin/role` | OWNER snapshot | assign a non-owner role (preserves credential `sessionVersion`) |
| `POST` | `/v1/admin/entitlement` | OWNER/ACCOUNT_ADMIN snapshot | set tier, status, seats (Enterprise seats are provisioned here) |
| `PUT` | `/v1/admin/team` | OWNER/ACCOUNT_ADMIN/MANAGER snapshot | replace roster (max 100 members, 16 KiB JSON) |
| `POST` | `/v1/purchases/verify` | snapshot bearer | verify Play token, reissue entitlement snapshot |
| `DELETE` | `/v1/account` | snapshot bearer | self-service account deletion (no request body; no email parameter) → `200 {ok, deleted:{credential, role, entitlement, rosterMember, bindings}}` |
| `POST` | `/v1/account/delete` | snapshot bearer | alias of `DELETE /v1/account` for clients that only POST (same body-less contract) |

Snapshot claims (v1): `sub`, `email`, `role`, `tier`, `effectiveTier`, `paymentStatus`,
`seats`, `team[]`, `iat`, `exp`, `jti`, plus the session claims `authTime` (original
authentication epoch seconds) and `sessionVersion` (email/credential sessions only). The
client parser ignores the extra claims; existing fields keep their names/types. Keep this in
sync with `AuthorizationSnapshot.kt` and `server/src/types.ts`.

Session model:

- `authTime` is set at sign-in and carried unchanged across every refresh; `/v1/auth/refresh`
  rejects (`401 Session expired`) when `now - authTime > MAX_SESSION_SECONDS` (default 30
  days), so a captured snapshot cannot be refreshed forever. Applies to both Google and email
  sessions. Legacy snapshots without `authTime` fall back to `iat`.
- Inspector credentials store `sessionVersion` (legacy records without it read as `0`).
  `POST /v1/admin/credential` replacing an existing credential increments it; `/v1/admin/role`
  keeps it. `requireSnapshot` enforces it on **every authenticated route**: for `email:<address>`
  snapshots that carry `sessionVersion`, a mismatch with the stored credential is rejected
  `401 Session revoked` — a password rotation invalidates existing snapshots immediately, not
  only their refresh chain. Legacy snapshots without `sessionVersion` stay valid while the
  credential exists (default version `0`); a removed credential is covered by the
  credential-revocation marker below. This check also runs on the account-deletion route (before its `allowDeleted` shortcut
  is applied), so a rotated-away snapshot can never delete the re-provisioned state.
  `/v1/auth/refresh` additionally requires the credential to exist (`401 Credential revoked`)
  and the version to match.

Server-side hardening on these routes (all fail closed):

- `/v1/auth/exchange` rejects a missing/blank `nonce` (400) and accepts the token's nonce
  claim when it equals the raw nonce or `sha256Hex(nonce)`.
- `/v1/auth/refresh` rejects a snapshot whose `sub` is `email:<address>` once that inspector
  credential has been deleted (401 `Credential revoked` / `account_deleted`) or rotated
  (`sessionVersion` mismatch, 401 `Session revoked`), accepts expired snapshots only within
  `REFRESH_GRACE_SECONDS` (default 86400 = 24h), and enforces the absolute `MAX_SESSION_SECONDS`
  ceiling (default 30 days) for both Google and email sessions. `requireSnapshot` applies the
  same deletion-tombstone and credential-`sessionVersion` checks to every authenticated route.
- `/v1/auth/email` and `/v1/auth/exchange` are rate limited per client IP with per-route
  buckets — 20 requests per route per window (`/v1/auth/email` and `/v1/auth/exchange` each
  get their own bucket; `AUTH_RATE_LIMIT_MAX` default 20, clamped 1..10000 /
  `AUTH_RATE_LIMIT_WINDOW_SECONDS` default 60, clamped 10..3600, 429 + `Retry-After`). Every
  response — wildcard CORS and an `ALLOWED_ORIGINS` allowlist alike — carries
  `Access-Control-Expose-Headers: Retry-After` so browser clients can read the retry hint.
  Limiter reads use the documented minimum KV cache TTL (`cacheTtl: 30` — Workers KV cannot
  disable caching and rejects lower values), `429`s never write, and a failed counter
  write fails open (the request proceeds) rather than turning sign-in into a 500. This KV
  limiter is best-effort (Workers KV is eventually consistent, per-colo and write-priced —
  free tier 1k writes/day); **Cloudflare WAF rate-limiting rules in front of the Worker are
  the primary control** and should target `/v1/auth/*` and `/v1/purchases/verify`.
- `/v1/auth/email` also applies per-account login-failure backoff independent of IP: failures
  that cross 5 lock the account for 30s, 10 for 2m, 15 for 15m (`429 {error: "account_locked"}`
  + `Retry-After`; applies equally to unknown emails so the response does not enumerate
  accounts). Only failed attempts write the counter; a successful sign-in clears it. The
  failure count accumulates across expired locks (so the 10- and 15-failure tiers are
  reachable) — a single failure after an expired lock only advances the count and does not
  re-lock until the next threshold is crossed. The KV record expires after 1h without failures
  (`expirationTtl`), which is the idle reset.
- KV consistency: per-account sensitive reads (credential, role, entitlement, team roster,
  deletion tombstone/completion/pending, credential-revocation markers `revoked:`,
  purchase-token bindings/index reads `purchase_token:`/`purchase_token_by_email:`, login
  failures, limiter counters) pass `cacheTtl: 30`, the platform minimum. KV is still eventually consistent: a write can take
  up to the cache/propagation window (tens of seconds) to be visible in another colo — e.g. a
  password rotation, deletion or role change may be honored slightly later by a request served
  from a different region. Strong consistency would require a Durable Object (or another
  strongly consistent store).
- `/v1/auth/exchange` returns `503 {error: "verification_unavailable"}` when Google's JWKS
  cannot be fetched/parsed (network error, non-2xx, no usable keys) — never a 500; malformed,
  badly signed, expired, wrong-audience/nonce tokens stay `401`. When Google returns an array
  `aud` claim, `azp` must equal `WEB_CLIENT_ID`.
- Team roster authorization: the default roster is stored under a stable `team:default` key,
  independent of `OWNER_EMAILS`, so changing the owner allowlist can never switch to an empty
  roster and silently drop roster-derived roles. A roster written by an older deployment under
  the previous owner-set-hashed key is read as a fallback until a stable roster is written; an
  explicit per-owner scope argument (not used by the routes) keeps its hashed key. Effective
  snapshot role precedence is `OWNER_EMAILS` (always
  `OWNER`) → ACTIVE roster row role (promotion/demotion/deactivation in `PUT /v1/admin/team`
  changes the **next** snapshot; an inactive member contributes no role) → inspector credential
  role (email sign-in/refresh with no role KV entry; refresh uses the same credential-role
  override as sign-in) → role KV. Role, roster and entitlement changes are **not** retroactive:
  an already-issued signed snapshot keeps its claims until its own `exp` (default 15 minutes,
  `SNAPSHOT_TTL_SECONDS`); the next refresh or sign-in applies the change. Demoting a roster
  manager or revoking an entitlement therefore has effect within one snapshot TTL. A roster
  `OWNER` row is rejected by the registry and clamped
  to `USER` if poisoned into KV. `PUT /v1/admin/team` and `Registry.setTeam` reject duplicate
  emails (case-insensitive, `400 invalid_members`) and non-boolean `isActive` / non-string
  `id`/`name` values, so one account cannot appear twice with different roles. A MANAGER call
  returns `403 admin_role_forbidden` if the payload adds an `ACCOUNT_ADMIN` row or drops,
  demotes or disables an existing one, and any non-OWNER caller gets `403 owner_role_forbidden`
  if the payload drops or alters an `OWNER_EMAILS` roster row (or a poisoned `OWNER` row).
- `/v1/purchases/verify` has its own limiter, separate from the auth routes, rate limited per
  account after snapshot auth and request-body validation (so malformed `400`s do not burn
  quota), and before any Play call: the fixed-window bucket is keyed by the SHA-256 of the
  caller's (lowercased) snapshot
  email (`PURCHASE_VERIFY_RATE_LIMIT_MAX` default 20, clamped 1..10000 /
  `PURCHASE_VERIFY_RATE_LIMIT_WINDOW_SECONDS` default 60, clamped 10..3600, 429
  `{error: "rate_limited"}` + `Retry-After`).
- `/v1/purchases/verify` expects the app to set Play `BillingFlowParams.setObfuscatedAccountId(sha256Hex(email.trim().toLowerCase()))`;
  a mismatch with Play's `obfuscatedExternalAccountId` is rejected as `Account mismatch`
  (legacy purchases without an account id are accepted). Recurring subscriptions carry Play's
  `expiryTime` and `GRACE_PERIOD` state. A recurring Play grant **requires a valid future
  `expiryTime`**: a missing/unparseable expiry is reported as `503 verification_unavailable`
  (`reason: "Subscription expiry missing"`, no writes, no binding) and a past expiry as
  `402 not_entitled`, so a Play subscription can never become an admin-style perpetual tier
  (no-expiry recurring records come only from `POST /v1/admin/entitlement`); cancel-at-period-end (`SUBSCRIPTION_STATE_CANCELED`
  with a future expiry) stays entitled (`ACTIVE`) until Play's expiry, and paid access is
  dropped once that expiry passes.
- `/v1/purchases/verify` token bindings store `{email, productId}` (legacy bare-email bindings
  have unknown product). A bound token re-sent with a different `productId` is rejected
  `402 product_mismatch` without touching the entitlement; legacy bindings never take the
  `AD_FREE` revocation path, so a subscription token cannot clear `hasAdFree` by being replayed
  with `productId: safetylog_adfree_299`. Malformed binding records fail closed as
  `403 purchase_token_replay`. A blank or malformed `ANDROID_PACKAGE` is our misconfiguration
  and returns `503 verification_unavailable` (never a Play 404 `not_found` verdict).
- `/v1/purchases/verify` response contract: `200 {ok: true, kept: true, snapshot, tier}` when
  Play reported `not_entitled` / `not_found` for a token bound to the caller but the stored
  recurring tier is still in force (status `ACTIVE`/`GRACE_PERIOD` with no expiry or a future
  one) and nothing was written — the tier is kept and a fresh snapshot is issued with
  `tier`/`effectiveTier` and the stored expiry unchanged (a `402` would make the client roll
  its grant back); `402 {error: "purchase_not_entitled", code, reason}` for genuine purchase
  verdicts (`code`: `not_entitled`, `not_found` for Play 404/410, `product_mismatch`,
  `account_mismatch`); `403 purchase_token_replay` for a token bound to another account;
  `503 {error: "verification_unavailable", reason}` when no verdict could be reached — either
  our own configuration is missing/broken (unconfigured/malformed/invalid service account,
  unknown product id) or verification threw (`reason: "Play verification unavailable"`:
  unusable private key, Google OAuth token failure, Play 401/403/5xx after the single token
  retry, network error). A `503` — of either kind — never modifies the stored entitlement and
  never binds the token; it is never a `500`. Only `not_entitled`/`not_found` on a token bound
  to the caller can modify the stored entitlement, and a change still returns `402`: a
  recurring tier that is no longer in force downgrades, and a bound `AD_FREE` token revokes
  lifetime ownership — an in-force recurring tier survives but the marker is removed (see
  below).
- Lifetime `AD_FREE` is stored as `hasAdFree` on the entitlement record (not a snapshot claim).
  It survives a later Pro/Enterprise purchase and a Pro lapse/expiry: the downgrade writes
  `AD_FREE/ACTIVE`, and an already-expired stored Pro no longer blocks a new `AD_FREE`
  purchase. Ownership is `hasAdFree === true` or a legacy
  record written as `tier: AD_FREE` before the marker existed (`ownsAdFree()`, `src/types.ts`).
  A record that owns `AD_FREE` and is **not** on an in-force recurring tier reports
  `effectiveTier: AD_FREE` and `tier: AD_FREE` whatever its stored status says, so a lapsed
  `INDIVIDUAL_PRO` / `ENTERPRISE` that falls back to the lifetime product reports
  `tier: AD_FREE, effectiveTier: AD_FREE, paymentStatus: CANCELLED` (and a
  `{tier: FREE, paymentStatus: CANCELLED, hasAdFree: true}` or
  `{tier: AD_FREE, paymentStatus: CANCELLED}` record snaps to `AD_FREE`); an in-force
  `INDIVIDUAL_PRO` / `ENTERPRISE` keeps reporting its own tier and the ownership re-surfaces
  as `AD_FREE` on lapse. `tier` is the realized tier except that an expired recurring record
  without lifetime AD_FREE keeps its stored `tier` (`INDIVIDUAL_PRO` / `ENTERPRISE`) for
  display with `effectiveTier: FREE`. A lapsed
  expiry masks `paymentStatus` to `CANCELLED` only when the stored status was entitled
  (`ACTIVE` / `GRACE_PERIOD`); a stored `PAYMENT_FAILED` is retained and reported as-is (as is a
  stored `CANCELLED`).
  One in-force predicate (`recurringInForce()`, `server/src/index.ts`) governs every Play write
  path: a recurring tier is in force while its stored status is `ACTIVE`/`GRACE_PERIOD` and it
  has no expiry (an admin-granted tier) or an expiry still in the future. A `not_entitled` /
  `not_found` verdict therefore downgrades only a recurring tier that is no longer in force, and
  an admin-granted tier with no expiry is never wiped by a Play `ON_HOLD`/`PAUSED` report.
  Ownership is revocable: re-verifying a bound `AD_FREE` token that Play reports as
  `not_entitled` / `not_found` (refund or revocation) clears `hasAdFree` — a recurring tier in
  force (ACTIVE/GRACE_PERIOD with no expiry or a future one) survives with the marker removed,
  otherwise the record becomes `{tier: FREE, paymentStatus: CANCELLED}` with the stored seat
  count. A Pro token lapse never clears a still-owned lifetime `AD_FREE` (it downgrades to
  `AD_FREE`).
  Verifying `AD_FREE` while a recurring tier is in force only records the marker (tier, status,
  seats and expiry are left alone); `POST /v1/admin/entitlement` preserves the marker on
  `AD_FREE` or recurring writes, and an admin write of `tier: FREE` deliberately revokes
  lifetime ownership (no marker is stored). That revocation lasts until the next successful Play
  verification: re-verifying an owned `safetylog_adfree_299` purchase grants `AD_FREE`/
  `hasAdFree` again, so a durable revocation requires refunding/revoking the Play purchase (the
  next re-verification of that bound token then clears ownership). When it rewrites the same
  recurring tier it also carries the stored `expiresAtMs` forward (a seat/status edit cannot
  strip a subscription's expiry); changing tier clears the stale expiry. Its `200` body reports
  the realized state (`tier`, `effectiveTier`, `paymentStatus`, derived with the same rules as
  `claimsFor`): a carried past expiry yields `effectiveTier: FREE`, `paymentStatus: CANCELLED`
  even though the write succeeded. To give a lapsed timed subscription a fresh grant, write
  `tier: FREE` (which clears the stored expiry) and then the target tier, or use a tier change.
  Purchase grants and lapse downgrades use the stored seat count, not the caller snapshot's.
- Request bodies are capped at 1 MiB of UTF-8 bytes; the count is taken while the body streams,
  so a missing or understated `Content-Length` cannot smuggle a larger body, and a body past the
  cap gets `400 bad_request`. The team roster is capped far lower because it is baked into every
  signed snapshot (and sent as a bearer header): `PUT /v1/admin/team` accepts at most 100
  members (`MAX_TEAM_MEMBERS`; `400 invalid_members` beyond that) and at most 16 KiB of
  serialized roster JSON (`MAX_TEAM_SNAPSHOT_BYTES`; `400 team_too_large`), keeping the worst
  issued JWT under ~24 KiB (Cloudflare's header limit is ~32 KiB and the 1 MiB body cap does not
  bound a JWT bearer header). The snapshot builder also deterministically truncates an oversized
  legacy stored roster prefix to the same 16 KiB budget; role derivation still uses the full
  stored roster. Team member `id`/`name`/`email` values with C0 control characters
  (`\u0000-\u001F`, `\u007F`) or lone UTF-16 surrogates are rejected (`400 invalid_members`), so
  JSON escaping (`\uXXXX`, 6 bytes per unit) can never expand a roster past the budget;
  `addedEpochMs`, when supplied, must be a finite number in `0..9_999_999_999_999` (13 digits,
  else `400 invalid_members`), and an absent/null value or an out-of-range value written
  straight to the registry falls back to the current time. Numeric env vars that are blank or
  non-numeric fall back to their defaults; rate-limit maxima clamp to 1..10000, windows to
  10..3600, `MAX_SESSION_SECONDS` to 60..31536000.
- Enterprise seats are **operator-provisioned** via `POST /v1/admin/entitlement` (`seats`).
  Play subscriptionsv2 line items do not expose a reliable seat quantity, so Play verification
  keeps the stored seats and never derives them from a purchase (a Play
  `safetylog_enterprise_monthly_seat` purchase grants ENTERPRISE with the stored seats, default
  1). App copy saying seats come from Play should be adjusted separately.
- Inspector password hashing uses PBKDF2-SHA256 with 100,000 iterations (~10-20 ms CPU). Workers
  Free has a 10 ms CPU limit, so run the Worker on a Paid plan (or a raised CPU limit) for
  `/v1/auth/email`; the per-account failure backoff bounds brute-force attempts.

## Account deletion (self-service)

`DELETE /v1/account` (or `POST /v1/account/delete`) implements the Play-required self-service
account deletion. The Android Settings **Account & Data → Delete Account & Data** action calls
this route (with **Clear Local Data**); the policy text is maintained separately.

- **Auth:** requires a valid signed snapshot (`requireSnapshot`; missing/invalid → 401). The
  target is always the snapshot's verified email (trimmed/lowercased) — there is no email
  parameter and one account can never delete another's data (role does not matter). Rate
  limited per account (`account_delete_rate`, `AUTH_RATE_LIMIT_*` config, same best-effort KV
  limiter and `Retry-After`).
- **Deletes, keyed by the SHA-256 of that email (all per-account keys the Worker stores):**
  1. inspector credential record (`cred:<hash>`).
  2. role KV entry (`role:<hash>`) and entitlement record (`entitlement:<hash>` — tier, seats,
     expiry and the lifetime `hasAdFree` marker).
  3. the caller's row(s) in the team roster (all team scopes; other members preserved; rows
     with role `OWNER` are never touched). This Worker stores no company OAuth/config keys —
     the registry only holds role/entitlement/team/credential/bindings/login-failure keys — so
     nothing else account-scoped exists to clear here.
  4. purchase-token bindings via the per-account index (`purchase_token_by_email:<emailHash>:<tokenHash>`):
     every binding write stores the binding (`purchase_token:<tokenHash>` = `{email, productId}`)
     plus this alias, so deletion lists only the small per-account prefix and deletes each
     alias and its `purchase_token:<tokenHash>` without ever reading binding values. Bounded:
     at most 10 list passes × 1000 keys, re-listing from the start after each page is deleted
     (so a KV cursor never skips keys removed during pagination). Legacy bindings written
     before the index existed (no alias) are not swept — none are expected in production, and
     any token re-verified later is rewritten with its alias.
  5. the per-account login-failure counter (`login_fail:<hash>`).
- **Tombstone and revocation marker:** account deletion writes a monotonic
  `deleted:<emailHash>` = epoch seconds **before** the destructive sweeps (marker TTL =
  `max(90 days, MAX_SESSION_SECONDS + REFRESH_GRACE_SECONDS + 60)`, so a long configured
  session ceiling can never outlive the marker):
  `max(now, previousTombstone + 1, caller authTime)`. Credential revocation
  (`DELETE /v1/admin/credential`) writes a **separate** monotonic `revoked:<emailHash>` marker
  (`max(now, previousRevocation + 1, deletionTombstone + 1)`) — never the deletion tombstone —
  so revoking a login invalidates all snapshots for that email on every route without making
  `DELETE /v1/account` treat the account as deleted. `requireSnapshot` checks the revocation
  marker and the deletion tombstone on **every authenticated route** (`/v1/me`,
  `/v1/auth/refresh`, all `/v1/admin/*` writes, `/v1/purchases/verify`, and `DELETE
  /v1/account`): any snapshot whose `authTime` (or legacy `iat`) is `<=` the applicable epoch
  is rejected immediately with `401 {error: "account_deleted"}`. Only the account-deletion
  tombstone check is skipped on the `DELETE /v1/account` path (its own repeat/no-op branch
  consults `deleted:` + completion/pending, never `revoked:`); an old pre-deletion snapshot
  calling DELETE after a credential revocation therefore gets `401`, never a 200 no-op. Both
  markers are **never cleared** by a fresh sign-in (they expire via their configured TTL):
  `POST /v1/auth/exchange` and a re-provisioned `POST /v1/auth/email` give the new snapshot
  `authTime = max(now, tombstone + 1, revocationMarker + 1)`, so a fresh sign-in — including
  one in the same second as the deletion/revocation — passes while old snapshots stay rejected.
  The fresh sign-in starts a clean account (default `USER`/`FREE`, no roster row, no
  entitlement). After deletion the credential is gone, so email sign-in fails until an OWNER
  re-provisions it.
- **Rotated credentials cannot use DELETE:** the credential `sessionVersion` check in
  `requireSnapshot` runs even on the deletion path, so a snapshot invalidated by a password
  rotation is rejected `401 Session revoked` and can never delete the re-provisioned
  credential, role, entitlement, roster row or bindings.
- **OWNER allowlist:** allowlisted accounts can still delete their stored credential /
  entitlement / roster row / bindings, but the `OWNER` role itself comes from `OWNER_EMAILS`
  configuration, so a subsequent Google sign-in is `OWNER` again with fresh default state.
- **Credential sequence:** the monotonic `cred_seq:<emailHash>` key is deliberately retained
  after deletion (one small key per email that ever had a credential). Re-provisioning starts
  at `max(previous sessionVersion, stored sequence) + 1`, so a pre-deletion credential token
  can never be revived by a delete/re-create cycle: the tombstone rejects it while it lives
  and the version check rejects it afterwards (`401 Session revoked`), and `requireSnapshot`
  enforces the version on every authenticated route.
- **Idempotent repeat:** a completed deletion records `deleted_done:<emailHash>` = the tombstone
  epoch. Calling DELETE again with a snapshot whose `authTime` is `<=` that tombstone epoch
  when the completion marker matches returns `200` with all-`false`/`0` values and makes **no
  account-state writes** — the tombstone and any later re-created account state are untouched
  (the per-account delete rate-limit bucket is still updated before this check, so spamming
  the repeat can return `429` with `Retry-After`). This
  includes an old pre-deletion Google token after a fresh sign-in re-created the account.
  Response contains booleans/counts only, no PII:
  `{ ok: true, deleted: { credential, role, entitlement, rosterMember, bindings } }` where
  `bindings` is the number of removed bindings.
- **Partial failure and pending marker:** cleanup is a sequence of KV operations and is not
  atomic. A pending marker `deleted_pending:<emailHash>` = `{deletedAt, authTime}` (the planned
  tombstone epoch and the initiating snapshot's authTime) is written **before** the tombstone,
  then the tombstone, then the sweeps: if the pending write fails no tombstone was written, so
  a retry still takes the normal deletion path (a tombstone without a pending marker would make
  retries look like unrelated no-ops). If a sweep fails the route returns a 5xx and no
  completion marker is written. Retrying with the **same** snapshot (tombstone and pending
  match its authTime) finishes the remaining deletes under that same tombstone epoch (never
  advancing it), then writes the completion marker and clears the pending marker. A **fresh
  sign-in** after the partial failure first **completes the interrupted sweep** (deletes the
  leftover credential/role/entitlement/roster row/bindings/login counter, writes the completion
  marker and clears the pending marker) before reading credentials or building claims, so the
  new account starts clean and no partially deleted data leaks into it — but only when the
  pending marker matches the tombstone epoch. A legacy tombstone without a pending marker (from
  a pre-pending build) or a leftover marker for a different epoch never triggers a destructive
  sweep: it stays in place enforcing snapshot rejection, and the re-created account is left
  alone. An orphan pending marker whose tombstone was never written touched no data and is
  simply dropped. After that,
  an old pre-deletion snapshot's repeat finds the completion marker (or no matching pending
  marker) and returns the idempotent no-op above. A new deletion of a re-created account
  (snapshot `authTime > tombstone`) advances the tombstone monotonically and writes a new
  pending marker for the new epoch.
- **Credential revocation ordering:** `DELETE /v1/admin/credential` writes its monotonic
  `revoked:<emailHash>` marker before deleting the credential and resetting the role, so a
  failure mid-way never leaves old snapshots valid; the retry is idempotent.

## Offline behavior

- **Snapshot TTL** is 15 minutes (`SNAPSHOT_TTL_SECONDS` default 900, clamped 60..86400). `REFRESH_GRACE_SECONDS`
  (default 86400 = 24h) is the server-side grace: an expired snapshot can still be exchanged
  at `/v1/auth/refresh` for a fresh one within 24h of its `exp`, but no refresh chain outlives
  `MAX_SESSION_SECONDS` (default 30 days from the original sign-in) or a password rotation.
- **Read-only UI** uses the cached signed snapshot offline while it is unexpired, and — as a
  bounded client-side offline grace — for up to **24h after `exp`** (`now <= exp + 86400s`).
  After that offline grace the cached snapshot no longer grants entitlements or ad-free; the
  app falls back to local state and re-authenticates when back online.
- **Privileged mutations** (tier/billing/seats/OAuth settings/team CRUD) still require an
  **unexpired** snapshot and connectivity; the 24h offline grace never applies to them —
  `AuthorizationPolicy.privilegedActionAllowed`.
- **Inspections** are unlimited on every tier and remain fully offline. Equipment
  registration/edit/import is local/offline but release builds require a verified session for
  equipment mutations (verified-owner fallback above excepted), and the Free tier's
  5-new-asset-registrations-per-calendar-month quota is enforced client-side (monotonic counter
  in app-private `safetylog_quota_prefs`, device-local and reset by Clear Local Data; Pro
  unlimited; Ad-Free does not unlock the quota).

### Client trust boundary (accepted residuals)

- The Free-tier monthly counter (`safetylog_quota_prefs`) and local billing entitlement prefs
  are plain app-private preferences. On a rooted/tampered device they can be edited; the quota
  is intentionally client-enforced and device-local (not a server-side paywall).
- After the 24h offline snapshot grace, local billing prefs decide Pro display/entitlement
  offline until the next successful snapshot refresh (documented offline grace trade-off).
- The verified-owner fallback trusts the Keystore-encrypted persisted session email/provider
  (the offline fallback is by design). Server-side privileged mutations (billing, team,
  OAuth config) still require a fresh signed snapshot; only local on-device equipment CRUD
  uses the verified-owner fallback.
- Legacy email-credential sessions: pre-`sessionVersion` snapshots remain valid until their
  own `exp` while the credential still exists (bounded by the 30-day `MAX_SESSION_SECONDS`
  ceiling and the deletion tombstone); credential rotation revokes new refreshes.
- On sign-in the app exchanges the Google ID token for a snapshot. There is no local USER
  fallback: when the server is unreachable or rejects the exchange, Google sign-in clears the
  local session and surfaces an error; email sign-in fails with an error and creates no
  session. Offline work only applies to an already-established field session.
- On dashboard creation the app attempts a refresh; the snapshot can also be refreshed by
  any successful privileged-action flow via `AuthorizationRepository.refresh()`.

## Verification

```bash
# server (Node 24+; `npm run typecheck` covers src/ and tests/)
cd server && npm ci && npm run typecheck && npm test

# app (compileSdk 37.2; Dockerfile.android installs platforms;android-37.2)
./gradlew testDebugUnitTest
```

New tests cover JWT signature verification and tamper rejection, snapshot expiry, API
error mapping with a fake transport, registry owner/role invariants, and the fail-closed
policy matrix.

## Follow-up fixes (2026-11-17)

- **Inspector email sign-in is now server-verified.** `POST /v1/auth/email` checks a
  PBKDF2-SHA256 password hash stored in the Worker KV. The app's email form now has a
  password field. A self-declared name/email can no longer grant a privileged role.
  Seed accounts with `POST /v1/admin/credential` (OWNER only); `OWNER` cannot be assigned.
- **Team roster CRUD is routed through the server.** Add/update/remove push the new roster
  to `PUT /v1/admin/team`, reissue a signed snapshot, and roll the local change back if the
  server rejects it. Server-side checks also reject ACCOUNT_ADMIN assignments by managers.
- **Snapshots auto-refresh** every 5 minutes while the app is alive, so a long-running
  session keeps its authoritative role/tier without a fresh sign-in.
- **Play purchase verification** still needs a Google Cloud service account with the
  `androidpublisher` scope and access to the app in Play Console. Without
  `GOOGLE_SERVICE_ACCOUNT_JSON` the endpoint fails closed. See the manual setup steps below.
- **D-06 / D-07 / D-08** are fixed in `docs-internal/TEAM_SYNC.md`, and **D-21** in
  `docs-internal/CREDENTIAL_ROTATION.md`.

## Deployed instance (2026-11-18)

The Worker is live at:

```
https://safetylog-auth.safetylog-auth.workers.dev
```

- Cloudflare account: the project's own Cloudflare account (account id and KV namespace id
  are deployment configuration — `<cloudflare-account-id>` / `<kv-namespace-id>` — and are
  not recorded in this document; read them from `npx wrangler whoami` and the KV namespace
  created in `wrangler.toml`)
- Worker: `safetylog-auth`, KV namespace binding `AUTH_REGISTRY`
- Secrets set: `SIGNING_KEY_PKCS8_BASE64`, `SIGNING_KEY_SPKI_BASE64`, `GOOGLE_SERVICE_ACCOUNT_JSON`
- `AUTH_API_BASE_URL` and `AUTH_PUBLIC_KEY_SPKI_BASE64` are per-machine build configuration
  (`gradle.properties`, environment, or CLI `-P`; the release validation fails the build when
  they are blank or malformed), so configured builds enforce server-issued decisions and an
  unconfigured release cannot be produced.

The Google service account (`<play-verifier>@<gcp-project>.iam.gserviceaccount.com`) was
invited to the Hex Engine Labs Play Console developer account and is listed under
**Users and permissions** as **Active / Never expires** (verified 2026-11-18). Play purchase
verification is now wired end-to-end: the app sends the purchase token to the Worker, the
Worker verifies it with the Play Developer API using this service account, and reissues a
signed entitlement snapshot. If verification ever fails (e.g. permission too narrow or no
matching purchase), it fails closed rather than granting a free tier.

## Play service account setup (manual, remaining step)

Completed: the service account and JSON key were created and the key is stored as the
Worker secret `GOOGLE_SERVICE_ACCOUNT_JSON`. One step remains in your browser:

1. Open <https://play.google.com/console> → **Users and permissions**.
2. Invite the Play verifier service account (`<play-verifier>@<gcp-project>.iam.gserviceaccount.com`,
   the `client_email` in the `GOOGLE_SERVICE_ACCOUNT_JSON` secret) with **View app
   information** access to the SafetyLog app, and accept the invite if needed.
3. Never commit the JSON key. If it leaks, rotate it in Google Cloud Console → **Keys**.
