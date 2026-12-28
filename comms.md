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
## 2026-12-27 — Full audit pipeline (worktree `full-audit-repair`, branch `air/full-audit-repair`)

User rules: full granular code review + repair -> DevOps review + repair -> UAT + repair -> regression + repair.
- Shape: swarm review (3 parallel reviewers: Worker server, Android data/security, Android UI/UX) -> parallel repair coders (server, Android core, UI) -> QA reviewer -> blocker fixes -> DevOps reviewer -> DevOps repair coder -> UAT on emulator-5554 (default + opt-in test-controls + local-config builds) -> Docker build/run UAT -> Stage 4 regression.
- Findings fixed: server 4H/7M/8L, Android data 1H/6M/8L, Android UI 4H/13M/9L, QA blockers 3 + 2 majors, DevOps 6H/8M/8L. Details: `docs-internal/AUDIT_2026-12-27.md`.
- Commits: `3cac214` (code), `c02f162` (DevOps), `94e3e9a` (.gitattributes LF from UAT finding), docs commit. Not pushed/merged.
- Verification: Android 146 tests 0 fail + debug/release assemble green; server typecheck + 53/53 tests; Docker image build + in-container assembleDebug 4m53s green; emulator UAT flows incl. CRUD, inspection/signature/PDF/cascade delete, notification, export; Pages internal docs moved to docs-internal/.
- Residual: deployed Worker not updated (needs owner `wrangler deploy`); emulator retains UAT state; fresh-inspection "DEFICIENT" wording for unverified checks (product decision); git history purge of old secrets remains a human action.
## 2026-12-27 — Round 2 audit pipeline (branch `air/full-audit-repair`)

- Rules repeated by user -> second pass on repaired state: swarm review (2 reviewers: Android, server+contract) -> parallel repair coders -> clean-clone CI job simulation -> emulator UAT -> regression.
- Findings: server 1 major + 7 minor; Android 1 high + 4 medium + 6 low + test gaps. Commit `ac48ea5` (server 53->63 tests, Android 146->175 tests).
- Verification: clean-clone CI sim all 3 jobs green (server 63 tests, android debug 47 tasks, android release 54 tasks); final local regression Android 175 tests 0 fail + debug/release assemble green; server typecheck + 63/63; round-2 emulator UAT (classifier preset -> Fire Extinguisher protocol; Enterprise->Free paywall simulation + lazy ads init) passed; default debug APK installed.
- Not pushed/merged. Docs commit follows.
## 2026-12-27 — Round 3 audit pipeline (branch `air/full-audit-repair`, commit `388a118`)

- Rules repeated again -> third pass: 2 reviewers -> parallel server/Android repair coders.
- Findings: server 1 blocker + 4 major + 3 minor; Android 3 high + 5 medium + 3 low. Repair commit `388a118`.
- Verified: server typecheck + 69/69 tests (+ wrangler dev streamed-body smoke); Android 191 tests 0 fail + debug/release assemble green; runtime UAT smoke pending emulator note.
- Residual: Worker deploy pending; on-device Google/Play flow + Play Console offer config unverified; admin AD_FREE grant implies lifetime by design.
## 2026-12-27 — Round 4 audit pipeline (branch `air/full-audit-repair`, commit `5c3fc21`)

- Rules repeated -> fourth pass: 2 reviewers -> parallel server/Android repair coders.
- Findings: server 1 major + 4 minor; Android 1 high + 3 medium + 3 low. Repair commit `5c3fc21` (server 69->74 tests; Android 191->203 tests).
- Verified: Android 203 tests 0 fail + debug/release assemble; server typecheck + 74/74 tests; clean-clone CI sim (server + Android debug) green; default debug APK installed on emulator.
- Not pushed/merged. Residual: Worker deploy pending; real Google/Play flows + Play Console offer config unverified.
## 2026-12-27 — Round 5 audit pipeline (branch `air/full-audit-repair`, commit `073468e`)

- Rules repeated -> fifth pass: 2 reviewers -> parallel server/Android repair coders.
- Findings: server 1 blocker + 2 major + 4 minor; Android 1 high + 4 medium + 4 low. Repair commit `073468e` (server 74->78 tests; Android 203->211 tests).
- Verified: Android 211 tests 0 fail + debug/release assemble green; server typecheck + 78/78 tests; default debug APK installed/launched on emulator (dashboard + banner verified).
- Not pushed/merged. Residual: Worker deploy pending; real Google/Play flows + Play Console offer config unverified; main-thread lazy billing init fallback remains theoretical.
## 2026-12-27 — Round 6 audit pipeline (branch `air/full-audit-repair`, commit `474e782`)

- Rules repeated -> sixth pass: 2 reviewers -> parallel server/Android repair coders.
- Findings: server 1 major + 4 minor; Android 3 high + 5 medium + 4 low. Repair commit `474e782` (server 78->82 tests; Android 211->222 tests).
- Verified: Android 222 tests 0 fail + debug/release assemble; server typecheck + 82/82 tests; default debug APK installed/launched on emulator, startup readiness gate verified visually (dashboard loads, banner visible).
- Not pushed/merged. Residual: Worker deploy pending; real Google/Play flows + Play Console config unverified; ack-then-late-reject needs Play Console refund (documented).
## 2026-12-28 — Round 7 audit pipeline (branch `air/audit-round-7`, commit `17c833f`)

- Rules repeated on new day -> seventh pass on main `ff247da` (release 1.0.22/25): 2 reviewers -> parallel server/Android repair coders.
- Findings: server 1 major + 3 minor; Android 0 critical/high, 2 medium + 9 low. Repair commit `17c833f` (server 82 tests asserted same count updated, Android 222->230 tests).
- Verified: Android 230 tests 0 fail + debug/release assemble (release needed gitignored signing material copied from main); server typecheck + 82/82; emulator default APK startup gate -> dashboard verified.
- Not pushed/merged. Residual: 1.0.22 (25) in Play lacks round-7 fixes; Worker deploy pending; real Google/Play flows + Play Console config unverified.