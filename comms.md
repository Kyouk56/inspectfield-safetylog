# Comms log — InspectField-Equipment Log (SafetyLog)

Orchestrator delegation record. Newest last.

## 2026-12-27 — Production-like debug build (worktree `production-like-debug`, branch `air/production-like-debug`)

- **Request:** "Review the dev version and make it more like a production version."
- **Shape:** sequence (code/emulator audit → coder → reviewer → orchestrator fixes); no swarm (one focused change set).
- **Findings:** emulator ran debug v1.0.19 with test controls forced on in every debug build — Developer Sandbox card, sandbox auth, role/tier simulation, paywall simulation, `BuildConfig.DEBUG` auth/upgrade bypasses, developer SHA-1 OAuth dialog.
- **coder:** commit `8052737` — `ENABLE_TEST_CONTROLS` opt-in only (`-PenableTestControls=true` / `SAFETYLOG_ENABLE_TEST_CONTROLS=true`), release forces false; `BuildConfig.DEBUG` branches now use `TestControls.isEnabled`; Settings and OAuth dialog hide dev UI when off. Verified compile + 105 unit tests; debug APK built.
- **reviewer:** pass with fixes — flagged corrupted UTF-8 bullet in `AuthDiagnosticsAndRoleCards.kt`; suggested doc sync, sandbox-referencing error copy, friendlier SSO messages.
- **Orchestrator post-review fix:** commit `8261416` — restored `•` (U+2022), reworded auth error strings that referenced Sandbox Mode, updated `docs/UAT_PLAN.md` and `docs/SERVER_AUTHORIZATION.md`; reran compile + 105 tests + `assembleDebug` (green).
- **Verification:** installed v1.0.21 (24) debug APK over old build on emulator-5554 (same debug signature); Settings shows "…& Preferences" with no Developer Sandbox card; role dialog uses release "Role Access:" mode; paywall has no simulation controls; Auth screen shows "Live Google OAuth Ready" with no sandbox buttons. AdMob still serves a "Test Ad" creative for the production unit ID on the emulator — not app-code driven.
- **Status:** commits on `air/production-like-debug`; not pushed or merged.
## 2026-12-27 — Commit + regression pass (production-like debug)

- Merged `air/production-like-debug` into `main` fast-forward (`21b8870` → `362189a`); worktree branch unchanged; not pushed.
- Android regression on `main` @ `362189a`: `:app:compileDebugKotlin :app:compileReleaseKotlin :app:testDebugUnitTest :app:assembleDebug :app:assembleRelease` → BUILD SUCCESSFUL; 105 unit tests, 0 failures (15 suites); release APK built through R8 + lintVitalRelease. Debug and release BuildConfig `ENABLE_TEST_CONTROLS=false`; `-PenableTestControls=true` yields debug `true` / release `false`.
- Server regression: `npm run typecheck` exit 0; `npm test` 24/24 pass.
- Emulator regression (emulator-5554, main-built debug APK v1.0.21 (24) installed over 1.0.19 preserving data): dashboard empty state, Reports, account menu → Inspector Profile, release-mode role dialog ("Role Access:", higher roles locked), paywall without simulation controls, Settings ("…& Preferences", no Developer Sandbox card), Privacy & Data Safety dialog, "Google Sign-In Configuration" dialog (no SHA-1 block; Client ID field + Cancel/Save), Microsoft sign-in rejected with "Microsoft sign-in is not available for this app.", theme Light/Dark/System toggle verified by pixel sample.
- No code changes in this pass; only this log and knowledge record updated.
- **Pushed 2026-12-27:** local commits rebased onto origin/main (872f544, 9 Dependabot commits) and pushed to origin/main (872f544..aa8a79f). Post-rebase re-verification: debug/release compile, 105 Android unit tests 0 fail, server typecheck + 24/24 tests.
