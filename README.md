# InspectField SafetyLog

InspectField SafetyLog (`com.safetylog.inspection.app`) is a local-first Android app for
commercial fire and life-safety equipment inspections (fire extinguishers, AEDs, eyewash
stations) with on-device storage, signed PDF reports, scheduled reminders and optional
Google Play subscriptions. A companion Cloudflare Worker verifies Google sign-in and Play
purchases and issues short-lived signed snapshots so roles and entitlements are decided
server-side.

## Repository map

| Path | Purpose |
|---|---|
| `app/` | Android app (Kotlin, Jetpack Compose, Room, Play Billing, AdMob). `app/build.gradle.kts` holds build config, release signing and `validateReleaseConfig`. |
| `server/` | Cloudflare Worker (`safetylog-auth`): Google ID token verification, KV registry, snapshot signing, Play purchase verification. See `server/README.md`. |
| `docs/index.html` | **Public** privacy policy + data-safety page served by GitHub Pages (`https://kyouk56.github.io/inspectfield-safetylog/`, account deletion at `#account-deletion`). GitHub Pages serves `docs/` only — nothing else in the repo is published. |
| `docs-internal/` | Internal engineering docs (review logs, UAT plan, server authorization, credential rotation, team sync, ad network plan). Never move these into `docs/`. |
| `PRIVACY_POLICY.md` | Repo copy of the privacy policy text. |
| `play_store_metadata.md`, `play_store_data_safety_export.csv` | Play Console listing copy and Data safety export. |
| `.github/workflows/ci.yml` | CI: server checks, Android debug build/tests, signed release build validation. |
| `Dockerfile.android` | Debug-APK build in Docker (Android platform 37.2 + build-tools 36.0.0). `.dockerignore` keeps keystores/secrets out of the build context. |
| `gradle.properties` | Committed non-secret build defaults (keystore path, alias, auth URL/public key, AdMob IDs). |
| `keystore.properties.example` | Documentation of the release signing inputs and their precedence. |

## Android build & test

Prerequisites: JDK 25 (Temurin) and an Android SDK with `platforms;android-37.2` and
`build-tools;36.0.0` (point `ANDROID_HOME` or `local.properties` at it).

```bash
# Compile, unit tests and debug APK
./gradlew :app:compileDebugKotlin :app:testDebugUnitTest :app:assembleDebug --no-daemon

# Signed, shuffled (R8) release APK — validates release configuration first
./gradlew :app:validateReleaseConfig :app:assembleRelease --no-daemon

# Play AAB (validation also runs automatically for assemble/bundle/package/sign release tasks)
./gradlew :app:validateReleaseConfig :app:bundleRelease --no-daemon
```

`validateReleaseConfig` fails (reporting every problem at once) when the release keystore
is missing/unreadable, any signing value is blank, `AUTH_API_BASE_URL` is blank or not a
valid `https://` URL with a host (no userinfo/fragment), `AUTH_PUBLIC_KEY_SPKI_BASE64` is
blank or not a decodable Base64 X.509 SPKI RSA public key of at least 2048 bits, or an
AdMob app/banner ID is blank, malformed (`ca-app-pub-<16 digits>~<digits>` for the app ID,
`ca-app-pub-<16 digits>/<digits>` for the banner ID), Google's test publisher
(`ca-app-pub-3940256099942544`), the all-zero publisher, or Google's exact test ID. Debug
builds are unaffected. Validation is wired to `assembleRelease`, `bundleRelease`,
`packageRelease`, `packageReleaseBundle`, `signReleaseBundle` and any
`assemble*Release` / `bundle*Release` task.

Local test controls (sandbox auth, role/tier simulation) are off by default and impossible
in release builds. Opt in for debug only with `-PenableTestControls=true` or
`SAFETYLOG_ENABLE_TEST_CONTROLS=true`.

## Configuration & signing precedence

Every build-config value is resolved in this order:

1. CLI Gradle property: `-PNAME=value`
2. Environment variable: `NAME=value`
3. `gradle.properties` (committed defaults)
4. `signing-secrets.properties` (gitignored, repo root; fallback for signing passwords)

Inputs: `SAFETYLOG_KEYSTORE_FILE`, `SAFETYLOG_KEYSTORE_PASSWORD`, `SAFETYLOG_KEY_ALIAS`,
`SAFETYLOG_KEY_PASSWORD`, `AUTH_API_BASE_URL`, `AUTH_PUBLIC_KEY_SPKI_BASE64`,
`SAFETYLOG_ADMOB_APP_ID`, `SAFETYLOG_ADMOB_BANNER_ID`. Test controls use
`-PenableTestControls` > `SAFETYLOG_ENABLE_TEST_CONTROLS` > off.

Never commit keystores or secrets: `keystore/`, `app/keystore/`, `*.jks`, `*.keystore`,
`*.p12`, `*.pfx`, `keystore.properties`, `signing-secrets.properties`, `server/wrangler.toml`
and `.dev.vars` are gitignored.

## Server (Cloudflare Worker)

Requires Node.js 24+.

```bash
cd server
npm ci
npm run typecheck   # tsc --noEmit over src/ and tests/
npm test            # tsx --test tests/*.test.ts

cp wrangler.example.toml wrangler.toml   # then fill in the KV namespace id
npm run keys                              # generate RSA signing keys (set as Worker secrets)
npm run dev                               # local wrangler dev
npm run deploy                            # wrangler deploy
```

Deployment steps and Worker variables (`REFRESH_GRACE_SECONDS`, `AUTH_RATE_LIMIT_MAX`,
`AUTH_RATE_LIMIT_WINDOW_SECONDS`, `ALLOWED_ORIGINS`, ...) are documented in
`server/README.md` and `docs-internal/SERVER_AUTHORIZATION.md`.

## CI

`.github/workflows/ci.yml` runs on push/PR to `main` with `permissions: contents: read`,
concurrency cancellation per ref, and all actions pinned to commit SHAs:

- **server** — Node 24, `npm ci`, `npm run typecheck`, `npm test`.
- **android** — JDK 25 + Android platform 37.2, `compileDebugKotlin`, `testDebugUnitTest`,
  `assembleDebug`.
- **android-release** — same toolchain, generates an ephemeral CI keystore and an ephemeral
  RSA auth public key, plus structurally valid CI-only auth URL / AdMob env values (which
  override `gradle.properties`), then runs `validateReleaseConfig`, `assembleRelease` and
  `bundleRelease`. It asserts the APK and AAB exist, verifies the APK signature with
  `apksigner verify --print-certs`, and checks `aapt2 dump badging` versionCode/versionName
  against the values parsed from `app/build.gradle.kts`, so signing, R8 and the Play AAB path
  are exercised on every push.
