# SafetyLog — Full UAT Plan

## Preconditions
- Android device/emulator (minSdk 26), account with Google Play Billing sandbox.
- Worker deployed (or `wrangler dev` on 8787) with KV namespace + RSA keys.
- Test data: 3 equipment items (extinguisher, AED, eyewash), 2 user roles.

## Journeys

### J1 Authentication
- J1.1 Google sign-in -> server verifies ID token -> snapshot issued; role/tier from KV.
- J1.2 Email inspector sign-in (PBKDF2) -> snapshot; wrong password rejected.
- J1.3 Owner creates/revokes inspector credential; role sync.
- J1.4 Offline refresh within 15-min TTL; expired snapshot rejected for privileged mutations; 24h server grace refresh (`REFRESH_GRACE_SECONDS` default 86400) and bounded 24h client offline grace for read-only entitlements after `exp`, then fallback/re-auth.
- J1.5 Sign-out clears session; no token leak in UI.

### J2 Equipment CRUD
- J2.1 Add equipment (tag, type, location, frequency) -> Room insert; reminder scheduled.
- J2.2 Edit equipment; reminder rescheduled.
- J2.3 Delete equipment; reminder cancelled.
- J2.4 Date picker stores correct calendar day in UTC (regression).
- J2.5 Checklist assignment via whole-token matching (no false positives).

### J3 Inspection
- J3.1 Full 5-check pass + signature -> save; next review date advanced; PDF available.
- J3.2 Deficiency requires notes; blocked otherwise.
- J3.3 Missing signature blocks save.
- J3.4 Free-tier quota (5/month) -> paywall on 6th.
- J3.5 Paywall: Free selection does not reactivate; paid selection launches Play.
- J3.6 Debug simulation only in opt-in test builds (debug with `-PenableTestControls=true` or `SAFETYLOG_ENABLE_TEST_CONTROLS=true`).

### J4 Reports / PDF
- J4.1 Generate PDF with correct check counts; no "NFPA 10" claim; no .tmp leftovers.
- J4.2 Signature embedded; null signature shows "no signature".
- J4.3 Share via FileProvider (dedicated dirs only).

### J5 Reminders
- J5.1 Exact alarm scheduled; lead-time clamp; overdue clears alarm.
- J5.2 BootReceiver reschedules within 30s.
- J5.3 Notification intent requires token; untrusted intent ignored.

### J6 Sync / Export
- J6.1 Encrypted package round-trip across devices (passphrase).
- J6.2 KDF iteration enforcement (reject 10k).
- J6.3 Webhook dispatch HTTPS only; no redirects; private hosts rejected.
- J6.4 Team roster encrypted at rest.

### J7 Billing
- J7.1 Play purchase -> entitlement granted only via server verification.
- J7.2 Lapsed subscription demotes to Free.
- J7.3 Refunded ad-free license cleared (bound `safetylog_adfree_299` token re-verifying as not entitled revokes lifetime ownership; an in-force Pro/Enterprise — ACTIVE or GRACE_PERIOD, with no expiry or a future one — is kept without the marker; admin `tier: FREE` revokes ownership until the next successful Play verification of the owned purchase, so durable revocation needs a Play refund/revocation).
- J7.4 Purchase-token replay blocked cross-account.

### J8 Admin / Roles
- J8.1 Viewer cannot manage assets on any tier.
- J8.2 Billing/team gated by role.
- J8.3 OWNER cannot be assigned via API.

### J9 Settings / Privacy
- J9.1 Webhook secret masked.
- J9.2 Crash vault fields encrypted; diagnostic export encrypted.
- J9.3 Data extraction rules exclude backup.

### J10 DevOps
- J10.1 CI green on push/PR.
- J10.2 Release build fails without keystore creds.
- J10.3 Schema export committed.
- J10.4 Docker build (`Dockerfile.android` installs `platforms;android-37.2` + `build-tools;36.0.0`; `.dockerignore` keeps keystores/secrets out of the context).

## Automation coverage gaps
Existing tests: ChecklistRegistry, AlarmCodes, PackageCrypto, TeamSyncEngine, EntitlementManager,
AuthFlow, EncryptedPayload, KeystoreInit, PlayBillingPolicy, RoleAndSubscription, ServerAuth,
ReminderAndSchedule, SafetyBannerAdConfig, ProfileMerge, PdfGenerator. Many tautological;
high-risk auth/billing/sync/crypto paths need behavior tests against real repos/DAOs.

## Exit criteria
All J1-J9 pass on a physical device; CI green; no Critical/High open findings.
