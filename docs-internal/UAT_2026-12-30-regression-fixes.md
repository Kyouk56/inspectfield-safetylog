# SafetyLog 1.0.26 (Build 29) - Post-1.0.25 regression fixes: granular review, repair, UAT (2026-12-30)

Not pushed / not uploaded to Play yet (pending user confirmation).

## Fixes (initial + review-repair round)
- Personal tiers (Standard Free / Ad-Free / Individual Pro) allow role USER to register/edit/delete own assets; Enterprise organizations keep role-gated fleet permissions (Enterprise USER sees no Register/Edit/Decommission).
- Verified owner (allowlisted email via Google or server-verified email sign-in, EMAIL requires server configured) defaults to OWNER in release without a live snapshot; authoritative snapshot wins; rejected session fails closed to USER; non-server release never elevates self-declared owner email; sandbox/demo/SSO providers never elevate. Release Settings shows Role Preview card for non-USER authoritative roles; dashboard Role & Permissions dialog previews lower roles; preview is downward-only (resolvePreviewRole) and resets on sign-out/restart.
- Free tier rule (user-clarified): UNLIMITED inspections; max 5 NEW asset registrations per local calendar month. Pro (INDIVIDUAL_PRO/ENTERPRISE) unlimited assets; Ad-Free never unlocks quota. Monthly asset-registration counter (new prefs keys free_asset_quota_month/count; legacy inspection counter ignored) is monotonic (deletes do not refund), keeps highest month key across clock rollbacks, persists slot BEFORE insert (fail-closed), treats duplicate tag as edit (no slot), Pro imports/registrations do not consume counter. Package import now requires asset-management permission, blocks new assets exceeding remaining free allowance, and surfaces counter failures; TeamSyncEngine counts only new imported assets.
- Review fixes applied: privilegedActionAllowed sessionRejected fail-closed at all call sites (Dashboard/ Auth/ AuthoritativeBilling); canMutate equipment-only verified-owner fallback requires server configured + non-rejected; signed-out Register/Edit on dashboard routes to Sign In screen (no dead-end form); dead canPreviewLowerRoles removed; InspectionViewModel billing helpers internally gated via canMutate + wired from MainActivity; Settings Role Preview toast feedback; switchTestRole ignores taps before first state emission; purge/load sandbox functions guarded by TestControls; InspectionViewModel quota/pending-upgrade machinery removed (inspections unlimited); Ad-Free paywall bullet clarified; Privacy policy date synced to Dec 30, 2026 (docs/index.html already Dec 30).
- Copy/metadata updated across Settings, dashboard license card, banners, Paywall, AuthModels tier subtitles, play_store_metadata, docs/index.html badge (1.0.26/29), in-app version assertions.

## Review swarm
4 read-only granular reviewers (Android data/auth, Android UI/flows, build/docs/tests, adversarial security) on the uncommitted diff; findings consolidated and repaired (2 security HIGH, 3 data MAJORs, UI medium/lows, build lows). All 382 Android unit tests pass after review, agy peer-review repairs, and release build.

## Granular emulator UAT (emulator-5554)
Builds: opt-in sandbox debug (-PenableTestControls=true, local auth) and signed release APK.
1. Free USER (sandbox signed-in, TestControls on, role USER, tier Free):
   - Register asset FE-901 OK ("1 of 5 free assets registered"), FE-902..FE-905 OK, counter increments to 5 of 5; DB shows exactly 5 assets.
   - 6th new asset FE-906: blocked, paywall sheet opens with updated copy (Standard Free: unlimited inspections + up to 5 new asset registrations/month; Ad-Free "asset quota unchanged: 5/month"; Pro unlimited asset registrations); error message shown; DB stays 5 assets; quota prefs count=5 month=2026-12.
   - Edit existing FE-901 at quota: allowed (location HallA -> HallAB), counter stays 5.
   - Unlimited inspections: 6 inspections saved on FE-901 (old 5/month cap gone); DB inspection_records count=6; all saved successfully (iterations 2..6 dashboard-ok).
   - Enterprise USER (tier Enterprise + role User): no Register control anywhere; asset action sheet shows only Log New Inspection / View Logs / Add to Calendar (no Edit/Decommission).
   - Individual Pro + USER: 6th asset FE-906 registers successfully; counter prefs stay 5 (Pro does not consume free counter); license card "Individual Pro - Unlimited assets & inspections".
   - Settings Subscription & Quotas card: "Monthly Asset Registrations: X of 5 used (inspections unlimited)" (Pro: Unlimited).
2. Release APK (fresh install, signed-out):
   - Dashboard Standard Free USER shows "0 of 5 free assets registered" + Register / Register First Asset visible.
   - Tapping Register First Asset routes to Sign In screen (Sign In with Verified Account) instead of a blocked form.
   - Settings: no Developer Sandbox; Subscription & Quotas shows "Monthly Asset Registrations: 0 of 5 used (inspections unlimited)".
   - logcat crash buffer clean.
3. Not device-exercisable without a signed-in owner Google/email account on emulator: release Settings Role Preview card rendering. Covered by resolveAuthoritativeRole/resolvePreviewRole unit tests + compile/code review.

## Final artifacts (prod cert da57baf0...b227; versionCode 29 / versionName 1.0.26)
- (superseded by cycle-2 rebuild below) AAB 14,554,844 B SHA-256 1872F2221449BA60C22A1348E7A20AE64EDD838B0F3E75A264A52BD1D30788A9
- APK 8,180,032 B SHA-256 B592EF1607AB780024D7FD15C7D916FBB086FFDD082042FD4F3C2A1FEDE6D37A
- Saved: release/InspectField-SafetyLog-v1.0.26-build29-release.{aab,apk}

## Residual/pending
- Push main + CI, Play alpha upload of 1.0.26 (29); paused tester outreach (group email + swaps).
- Live Google/email sign-in still device-unverified as before; emulator owner-role UI not device-verified.
## agy peer review (gemini-4-neon-medium) + follow-up repairs (2026-12-30)
- Ran agy --print --model gemini-4-neon-medium --mode plan (read-only; agy executed :app:testDebugUnitTest --rerun-tasks: 379 tests pass at that point; handed execution back).
- Findings + repairs: HIGH Room @Upsert returns -1L on update corrupting returned IDs (tryCreateEquipment now returns explicit item.id/existing.id on edit/dup; test fake mimics Room -1L; added edit-id test); MEDIUM import quota atomicity/retry hint/sessionRejected (added EntitlementManager.reserveEquipmentCreations under mutex before transaction, PrefsFreeQuotaStore.write uses commit + throws, removed misleading retry message, canImportNewAssets fails closed on rejected session/signed-out server-configured, fail-closed if manager missing; test added); MEDIUM Role Preview copy now says billing uses real role and team/server changes restricted while previewing; MEDIUM AD_FREE progress bar/fraction now uses !isPro / isProTier (test added); MEDIUM quota counter stale after Clear Local Data (EntitlementManager.notifyQuotaStoreChanged + AccountDataManager onQuotaStoreCleared hook wired in SafetyLogApp); LOW resolveReadOnlyRole/rememberAuthoritativeRole now pass signed-in email/provider/testControls through resolveAuthoritativeRole rules (test added); LOW clear role preview on account email change, signed-out register redirect respects local-only canMutateEquipmentNow, delete-refusal toast checks equipment gate.
- Post-agy verification: 382/382 Android unit tests green; assembleRelease + bundleRelease + validateReleaseConfig PASS; final signed artifacts above installed on emulator-5554 and release smoke re-passed (Standard Free USER dashboard 0 of 5 free assets registered, Register First Asset routes to Sign In screen, no FATAL EXCEPTION).
- All prior granular emulator UAT results remain valid (core flows unchanged by peer repairs; affected paths unit-tested + release-smoke rechecked).
## Rule-driven granular DevOps review + repair (2026-12-30)
- 2 DevOps reviewers (build/CI/release/artifacts; runtime/ops/server/security/docs). Repairs:
  - Docs drift fixed: SERVER_AUTHORIZATION.md + server/README.md now document client AUTHORIZED_OWNER_EMAILS mirror, verified-owner default/fallback gates (snapshot wins, EMAIL requires server, sessionRejected fails closed, local equipment fallback exception), release downward-only Role Preview, and updated offline/quota wording; new server test `server/tests/owner-allowlist.test.ts` validates client allowlist well-formedness and that SERVER_AUTHORIZATION.md lists every allowlisted owner + OWNER_EMAILS sync rule.
  - CI: server job adds npx wrangler deploy --dry-run --config wrangler.example.toml; android-release generates a random ephemeral keystore password at runtime (no literal dummy password); verifies AAB (size, base manifest entry, jarsigner verify) and uploads signed APK/AAB via pinned actions/upload-artifact (v7.0.2, 14-day retention).
  - Quota store disclosed as device-local client-enforced in PRIVACY_POLICY.md + docs/index.html ("Free tier monthly new-asset counter is local app-private prefs, not account-linked, not transmitted; Clear Local Data resets it").
  - Clear Local Data now also clears safetylog_crash_vault prefs (CrashLogVault cloud-telemetry opt-in) via ACCOUNT_PREFS.
  - Repo hygiene: gitignored + untracked CLAUDE.local.md and .claude/settings.local.json.
  - Pending (needs user confirmation): commit/push so CI/Pages serve 1.0.26 (29) before Play alpha upload.

## Full granular UAT re-run on final post-DevOps build (sandbox debug + signed release, emulator-5554)
- Sandbox opt-in debug (fresh install, signed-in demo account, USER/Free): registered FE-921..925 (counter 1->5 of 5; 6th FE-926 blocked with paywall/copy, DB stays 5 assets, quota prefs count=5); edit FE-921 at quota succeeded (Hall921->Hall921B, counter stays 5); 6 inspections saved on one asset (DB inspection_records=6, 5 assets remain); Clear Local Data immediately returned dashboard to "0 of 5 free assets registered" and emptied quota prefs + crash-vault prefs (agy fix verified); logcat clean.
- Final signed release APK fresh install (signed-out): dashboard Standard Free USER "0 of 5 free assets registered", Register visible, Register First Asset routes to Sign In, Settings no Developer Sandbox + quota copy, 0 FATAL EXCEPTION.

## Full granular regression testing (final)
- Android unit tests 382/382 pass (0 failures/errors); validateReleaseConfig + assembleRelease + bundleRelease PASS.
- Server: npm run typecheck exit 0; npm test 135/135 pass (incl. 2 new owner-allowlist tests); wrangler dry-run with wrangler.example.toml PASS.
- CI YAML parsed (jobs: server, android, android-release; release job 11 steps).
- Final artifacts verified: AAB 14,554,844 B SHA-256 1872F2221449BA60C22A1348E7A20AE64EDD838B0F3E75A264A52BD1D30788A9 (jarsigner verified, base manifest present); APK 8,180,032 B SHA-256 B592EF1607AB780024D7FD15C7D916FBB086FFDD082042FD4F3C2A1FEDE6D37A; prod cert da57baf0...b227; versionCode 29/1.0.26.

## Final agy peer review (gemini-4-neon-medium) + follow-up repairs (2026-12-30)
- agy read-only final peer review handed execution back (ran Android 382 tests, server 135 tests + typecheck + wrangler dry-run; no edits). Findings: HIGH CI AAB checks via `grep -q` pipes under `set -euo pipefail` can SIGPIPE-fail (unzip 371 entries / jarsigner 382 lines); MEDIUM documented AAB SHA-256 was truncated by 2 chars (missing `60`); LOW control-character corruption in UAT/comms notes; LOW ephemeral CI keystore password not masked.
- Repaired: ci.yml captures `unzip -l` to a file and captures `jarsigner -verify` output before matching (no pipe with early-closing grep), adds `::add-mask::$PASS`; corrected AAB hash to 1872F2221449BA60C22A1348E7A20AE64EDD838B0F3E75A264A52BD1D30788A9 in UAT doc + comms; cleaned all control bytes/typos from UAT doc + comms. CI YAML re-parsed OK (server 6 steps, android-release 11 steps). No code/artifact changes required (release artifacts unchanged).

## Rule-5 agy peer review (gemini-4-neon-medium) + validation/repair (2026-12-30)
- Rule 5: passed the working-tree diff to agy (Neon Medium) for read-only peer review/analysis; agy returned execution/changes as findings only (0 files modified by agy — verified via SHA-256 snapshot of all .kt files before/after; agy ran Android 382 tests + server 135 tests/typecheck/wrangler dry-run).
- agy verdict: no HIGH/MEDIUM findings; all four earlier repairs verified (CI masking + no-SIGPIPE AAB checks, AAB hash corrected, control chars gone, artifact hashes match); 1 LOW: leftover typo in this UAT note ( ests/owner-allowlist.test.ts).
- Validated and repaired by orchestrator: line 47 now reads ` server/tests/owner-allowlist.test.ts `; re-grepped no leftover  ests/ occurrences. No code, CI, or artifact changes required — release artifacts unchanged (AAB 14,554,844 B SHA-256 1872F2221449BA60C22A1348E7A20AE64EDD838B0F3E75A264A52BD1D30788A9; APK 8,180,032 B SHA-256 B592EF1607AB780024D7FD15C7D916FBB086FFDD082042FD4F3C2A1FEDE6D37A).

## Cycle 2 (rule 1-5 re-run requested by user, 2026-12-30)

### Rule 1-2 repairs folded into this build
- Rule-1 code review (3 reviewers: data/auth, UI/flows, security) repairs: AppDaos.getEquipmentByTag `COLLATE NOCASE` (legacy lowercase tag rows dedupe; test); `privilegedActionAllowed` verified-owner fallback requires `serverConfigured`; `isVerifiedOwner` requires server-configured build (Google + server-verified EMAIL); `resolveAuthoritativeRole` fails closed to USER for non-server release; `EntitlementManager` fails closed on null quota store; TeamSyncEngine in-transaction `ImportQuotaRaceException` rollback + second `canImportNewAssets()` recheck; new `DashboardViewModel.isProUserNow()`/`canManageAssetsNow()` fresh helpers wired into both equipment-form factories (no stale `uiState.value` reads); Role dialog billing row uses authoritative role; delinquency + quota-block copy corrected; dead `AssetActionBottomSheet.userRole` param removed; `switchTestRole` returns Boolean and Role Preview toasts only when applied; `InspectionViewModel.Factory.canMutate` required; test fakes mimic Room `@Upsert`.
- Rule-2 DevOps review repairs: `EntitlementManager.releaseEquipmentCreations` (mutex, clamped at 0) called on ImportQuotaRaceException rollback; Crash-vault Export Report now launches a real `ACTION_SEND` share chooser via FileProvider (`cache-path diagnostics` in file_paths.xml) instead of a no-op; CI adds docs `Version: X (Build Y)` badge gate vs build version and renames uploaded artifacts `safetylog-ci-smoke-<sha>`; badging check no longer uses a head pipe; `[observability]` logs enabled in wrangler.example.toml + local wrangler.toml (dry-run PASS; live Worker deploy pending confirmation); server/README qualifies local-decision claims and adds live-`OWNER_EMAILS` deploy checklist; SERVER_AUTHORIZATION trust-boundary residuals split server-side vs local-equipment + legacy email-session residual; owner-allowlist test also scans server/README.

### Rule 3 full granular UAT re-run (emulator-5554, sandbox opt-in debug + rebuilt signed release)
- Sandbox (signed-in USER, Free): registered FE-931..FE-935 (counter 1->5 of 5); 6th FE-936 blocked with paywall (copy verified: unlimited inspections + up to 5 asset registrations/month; Ad-Free "asset quota unchanged: 5/month"); DB 5 assets; quota prefs count=5 month=2026-12.
- Edit existing asset at quota: allowed (FE-931 Hall931 -> Hall931Z, counter stays 5).
- Unlimited inspections: 6 inspections saved on one asset (DB inspections=6, assets=5).
- Crash-vault Export Report: share sheet opens with `SafetyLog_Diagnostic_Vault_*.safetylog.enc` (Gmail/Drive/Quick Share targets) — the previous no-op is fixed.
- Enterprise + USER: no Register controls; asset sheet has no Edit/Decommission.
- Individual Pro + USER: 6th asset FE-936 registered (DB 6 assets; free counter prefs remain 5); Settings shows "Monthly Asset Registrations: Unlimited (inspections always unlimited)".
- Clear Local Data: dashboard immediately "0 of 5 free assets registered", empty vault, quota prefs cleared (empty map).
- Rebuilt signed release APK fresh install (signed out): dashboard Standard Free USER "0 of 5 free assets registered" + Register visible; Register First Asset routes to Sign In; Settings no Developer Sandbox + "Monthly Asset Registrations: 0 of 5 used (inspections unlimited)"; logcat 0 FATAL EXCEPTION.

### Rule 4 full granular regression (final build)
- Android `:app:testDebugUnitTest --rerun-tasks`: 54 suites, 385 tests, 0 failures/errors.
- `:app:validateReleaseConfig :app:assembleRelease :app:bundleRelease`: PASS (validateReleaseConfig, R8/lintVital).
- Server: `npm run typecheck` exit 0; `npm test` 135/135 pass; `wrangler deploy --dry-run` PASS for wrangler.example.toml and local wrangler.toml (observability config accepted).
- CI YAML parses: jobs server (6 steps), android, android-release (11 steps, docs badge gate + ci-smoke artifact).
- Version consistency: build 1.0.26/29 == docs/index.html badge == play_store_metadata notes; privacy date Dec 30 2026; 0 stale "5 inspections"/"4 audits"/old quota key hits in app/docs; no tracked secrets/binaries; 0 control chars in UAT/comms.
- Final artifacts (prod cert da57baf0...b227, versionCode 29 / 1.0.26):
  - AAB 14,557,857 B SHA-256 2A7FC158B51981675C694B3A94EF325C07F8B570C3FEBD69C1C6E51B8770D66F (jarsigner verified, base/manifest entry present)
  - APK 8,180,060 B SHA-256 4484685B3B2E34812CF15FE3FC7BA7C05AAE26E0B8CE58C87F8D0F4AA369D0C1
  - Saved at release/InspectField-SafetyLog-v1.0.26-build29-release.{aab,apk}


### Rule 5 agy peer review (gemini-4-neon-medium) + orchestrator validation/repair (cycle 2)
- agy read-only review (0 files changed by agy; verified by SHA-256 snapshot; ran Android 385 tests, server 135 tests/typecheck/wrangler dry-run). Verdict: no BLOCKER/HIGH/MEDIUM; 3 LOW:
  - resolveBillingGateRole did not fail closed for non-server release builds -> now returns USER unless serverConfigured && verifiedOwner (or test controls); AuthBillingGateRoleTest updated (non-server release USER; test build MANAGER).
  - AuthViewModel.canMutateNow null-app fallback localFallbackAllowed now requires TestControls.isEnabled && !serverConfigured.
  - Corporate billing restriction card uses authoritativeRole.title instead of preview role title.
- Orchestrator validated/repaired all 3; Android 385/385 tests, assembleRelease/bundleRelease PASS; release smoke re-passed (signed-out 0 of 5 free assets registered, Register First Site routes to Sign In, 0 FATAL).
- Final artifacts after agy repairs (supersede earlier cycle-2 hashes; prod cert da57baf0...b227, v29/1.0.26):
  - AAB 14,557,912 B SHA-256 36507A6D1D281FA02D69C851679BFAC9078E91C67FFA4977CBC188845F5D9AE7
  - APK 8,180,060 B SHA-256 BECF53369DFB57897F5DE6335859B68E2A7F7971C36BFFBC1C234AA7C29B3233

## Push + CI/Pages (2026-12-30)
- Pushed commit 2e8b8eb to origin/main. CI run 52799305885 SUCCESS 3/3 (server + Android debug + release validation with docs badge gate and ci-smoke artifact); Pages run 52799302501 SUCCESS -> live policy page Version 1.0.26 (Build 29), Dec 30, 2026. Pending: Worker deploy (observability), Play alpha upload, tester outreach.

## Worker deploy + Play alpha submission (2026-12-30)
- Worker safetylog-auth deployed: version 702eb00a-0e82-4203-8e07-d938ec8982cc (observability logs enabled in wrangler.toml); /health 200.
- Play alpha release 29 (1.0.26) uploaded (AAB 14,557,912 B), v1.0.26 notes, 100% rollout, submitted: Publishing overview shows Changes in review / quick checks running.

## 2026-12-30 - v1.0.27 (Build 30): premium icon + splash refresh
- Design iterations: removed rejected halo/shadow/rim; removed failed Hex Engine Labs watermark (avatar too detailed/dark; collapsed to smudge, then a dot); reverted flame-tipped check that looked like a stray brush stroke.
- Final design: deep navy gradient tile with soft warm radial glow (12%) + subtle glass sheen; layered amber->ember shield with clipped gloss/shade and fine inner rim; clean white embossed check (round caps); matching in-app splash lockup (dark emblem tile + title/subtitle/progress), monochrome/themed shield-with-check-cutout launcher layer, dedicated status-bar notification icon, dashboard brand mark cutout glyph.
- Files: ic_launcher_background.xml/ic_launcher_foreground.xml (premium vectors), ic_launcher_monochrome.xml, ic_brand_mark.xml, ic_notification.xml, mipmap adaptive XMLs, MainActivity splash, DashboardScreen header, InspectionReminderManager/InspectionAlarmReceiver notification icons.
- Verification: 385/385 Android tests; assembleDebug/assembleRelease/bundleRelease + validateReleaseConfig PASS; emulator-5554 release install launches to dashboard (0 of 5 free assets registered), no FATAL; artifacts AAB 14,565,098 B SHA-256 4B501175AB36B54BC5754A6F7A8AF5C0284D966F1FFE52E61706F236992FD5FA; APK 8,185,912 B SHA-256 1F0340D39D8BAB40F4830AD495013B5D9E4AFCC8698C7CBDE3EF55D31D0B6C88; prod cert da57baf0...b227; saved release/InspectField-SafetyLog-v1.0.27-build30-release.{aab,apk}.
## v1.0.27 (30) push, CI and Play alpha submission (2026-12-30)
- Committed 39313a4 (icon/splash/brand mark + version 1.0.27/30 + release notes) and pushed to origin/main.
- CI run 52865901868 SUCCESS 3/3 (Server typecheck+tests, Android compile+385 unit tests+debug APK, Android release validation + signed R8 APK/AAB). Pages run 52865900235 SUCCESS -> live policy page Version 1.0.27 (Build 30).
- Play Console Closed testing - Alpha: release 30 (1.0.27) uploaded (AAB 14,565,098 B), v1.0.27 notes, 100% rollout; submitted -> Publishing overview shows Changes in review with quick checks running (release details In review). API read confirms alpha track release 30 status completed (100% rollout). Previous release 29 (1.0.26) live on alpha.