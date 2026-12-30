# Privacy Policy for InspectField – Equipment SafetyLog

**Effective Date:** October 22, 2026  
**Last Updated:** December 30, 2026  
**Application ID:** `com.safetylog.inspection.app`  
**Publisher:** Hex Engine Labs  
**Contact:** hexenginelabs@gmail.com

---

## 1. Overview & Local-First Philosophy
InspectField SafetyLog ("the Application") is an offline-capable, local-first commercial life safety compliance utility built for fire safety inspectors, facility managers, and safety compliance officers.

We believe that your facility's safety records belong to you. By default, **all inspection logs, equipment registries, technician digital signatures, defect tags, and audit histories are stored locally in the app's private storage** (the Android app sandbox; if your device has storage encryption enabled, that device-level protection applies). The Application does **not** separately encrypt its Room database (`safetylog_db`) or signature/photo files; sensitive secrets such as authentication tokens, team/roster and webhook secrets and crash-vault entries are encrypted with Android Keystore-backed AES-256-GCM (see Section 3). Inspection data is transmitted off the device only when you sign in to the account service, verify a purchase, or configure optional backups (see Section 4). The Free tier's monthly new-asset registration counter (5 per calendar month) is kept in local app-private preferences on the device; it is not linked to your account across devices and is not transmitted to our servers, and clearing local app data resets it. We do not sell, rent, or monetize your personal or inspection data.

---

## 2. Information We Collect and How We Use It

### A. Information Stored Locally on Your Device
- **Equipment Asset Data:** Tag IDs, serial numbers, equipment types, physical location descriptions, and inspection frequency protocols (NFPA 10, NFPA 25, NFPA 72, OSHA 1910.151).
- **Inspection Checklists & Records:** Passed/Deficient verification responses, pressure gauge readings, tamper seal observations, defect descriptions, and timestamps.
- **Digital Signatures:** Touch-drawn digital inspector signatures collected on-device, attached to locally generated PDF reports.
- **Inspector Profile Metadata:** Inspector name, company name, certification license numbers (e.g. NICET, State Fire Marshal), and contact email/phone for display on generated PDF inspection reports.

### B. Information Transmitted to the Account Service (Cloudflare Worker)
When you sign in, verify a purchase, or use team-role features, the Application sends data over HTTPS to our account service — a Cloudflare Worker at `safetylog-auth.safetylog-auth.workers.dev` (see Section 4.A):
- **Google sign-in:** the Google ID token returned by Android Credential Manager is sent to the Worker for verification; the Worker obtains your verified email address (and Google subject identifier) from that token.
- **Email sign-in:** your email address and password are sent to the Worker, which verifies the password against a stored PBKDF2-SHA256 hash. The plaintext password is never stored.
- **Purchase verification:** Google Play purchase tokens and product IDs are sent to the Worker to verify entitlements with Google Play.
- **Team roster:** company administrators submit team member entries (name, email, role, active status) to the Worker.
The Worker stores only the account data listed in Section 4.A, and only for authentication, authorization, team management, and billing-entitlement enforcement.

### C. Device Permissions & Hardware Access
The app's own source manifest declares the following permissions (and an optional, non-required `android.hardware.camera` feature declaration that does not grant camera access):
- **Internet (`android.permission.INTERNET`):** HTTPS connections to the account service (sign-in, entitlement verification), Google Play In-App Billing, Google AdMob ad requests on the free tier, and any optional backup destinations you configure. Inspection workflows remain fully usable offline.
- **Network state (`android.permission.ACCESS_NETWORK_STATE`):** checks whether a network connection is available so the app can behave correctly offline (fail closed for privileged account actions and avoid network calls when offline).
- **Notifications (`android.permission.POST_NOTIFICATIONS`):** used solely to display high-importance scheduled inspection due-date reminders that you configure. We do not send marketing, promotional, or remote push tracking notifications.
- **Exact Alarms (`android.permission.SCHEDULE_EXACT_ALARM`):** used to trigger calendar-precise reminder alarms for recurring NFPA/OSHA inspection schedules (monthly, quarterly, semi-annual, annual). The alarm manager schedules are calculated on-device.
- **Device Reboot (`android.permission.RECEIVE_BOOT_COMPLETED`):** used solely to restore your scheduled inspection alarms in the system `AlarmManager` after your device restarts so compliance due dates are not missed.
- **Vibrate (`android.permission.VIBRATE`):** used for haptic feedback in the signature pad and dialog controls.
- **Photos (System File Picker, No Camera Permission):** the Application does not request `android.permission.CAMERA`. Photos are attached only when you choose an existing image through the Android system file picker, and are copied into the app's local private storage. Photos are never uploaded to advertising networks.
- **Device Calendar (Zero-Permission Intent):** when you tap "Add to Device Calendar", the application launches your device's native Calendar app via Android's standard `ACTION_INSERT` contract with pre-populated event details and recurrence rules (`RRULE`). The Application does **not** read your calendar or request calendar permissions.

### D. Permissions Declared by Bundled SDKs
The merged (installed) Android manifest also contains permissions added by the third-party libraries packaged in the app, not by our own source manifest: `com.android.vending.BILLING` (Google Play Billing Library); `com.google.android.gms.permission.AD_ID`, `android.permission.ACCESS_ADSERVICES_AD_ID`, `ACCESS_ADSERVICES_ATTRIBUTION`, `ACCESS_ADSERVICES_TOPICS`, `WAKE_LOCK` and `FOREGROUND_SERVICE` (Google Mobile Ads SDK and bundled mediation/transport libraries); `USE_BIOMETRIC` and `USE_FINGERPRINT` (AndroidX Credential Manager dependencies); and the app-scoped `DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION` (internal AndroidX receiver protection). The merged manifest also adds `<queries>` entries for Google Play Billing, browser/Custom Tabs, MRAID ad actions, the Facebook app (Meta Audience Network adapter) and Google Play. None of these grants the app access to your inspection records; the `AD_ID` permission is used by the Google Mobile Ads SDK for advertising on the free tier.

---

## 3. Cryptographic Security & Android Keystore
- **Android Keystore MasterKey:** authentication tokens, cached session/authorization snapshots, team roster and webhook secrets, and crash-vault entries are encrypted using AES-256-GCM keys held in the Android Keystore. On devices with a hardware keystore (TEE or StrongBox HSM) the keys stay in hardware and are not exportable; on devices without one, including many emulators, the Android Keystore software implementation protects them.
- **Room Database & Media Files:** the Room database (`safetylog_db`) and signature/photo files are stored in the app's private storage without separate application-level encryption. Rely on your device's storage encryption and lock screen for at-rest protection.
- **Crash Log Vault:** application crash logs and diagnostic traces are encrypted and stored only in a private local vault (`CrashLogVault`) on your device; the app has no crash-reporting or analytics SDK and does not upload crash logs. A cloud-telemetry toggle exists in Settings and is off by default; when enabled it only records your preference on-device. You can export or clear crash traces at any time in Settings.

---

## 4. Third-Party Services & Sub-Processors

### A. Account Service — Cloudflare Workers + KV
- **Provider:** Cloudflare, Inc. (Cloudflare Workers and Workers KV), operated for Hex Engine Labs at `https://safetylog-auth.safetylog-auth.workers.dev`. Transport is HTTPS/TLS only.
- **Data processed/stored:** account email address (stored as a hashed key plus the email in signed snapshots/roster entries), PBKDF2-SHA256 password hash and salt (never the plaintext password), account role, subscription tier, payment status, entitlement expiry/seats and lifetime ad-free flag, purchase-token bindings (the purchase token itself is stored only as a SHA-256 hash key mapped to a binding of `{email, productId}`), team roster entries (member id, email, name, role, active flag, added date), and short-lived rate-limit/backoff counters. When verifying a purchase with Google Play, the Worker sends Google Play an obfuscated account ID derived by SHA-256 from the lowercased account email; that obfuscated ID is not stored in the binding.
- **Signed snapshots:** the Worker issues signed authorization snapshots (JWT RS256, default lifetime ~15 minutes, refreshable while within the refresh grace window, 30-day maximum session) which are cached on-device to decide roles and entitlements.
- **Purpose:** authentication, authorization (role) enforcement, team roster management, and Google Play billing-entitlement enforcement.
- **Retention:** account records are kept until you delete your account (in-app "Delete Account & Data" or the external request in Section 5) or an administrator removes them. Account deletion leaves a 90-day deletion marker keyed by a SHA-256 hash of your email (retained for the full 90 days even if you sign in again); authorization snapshots issued before deletion are rejected immediately by every authenticated endpoint and cannot refresh. See Cloudflare's Privacy Policy: https://www.cloudflare.com/privacypolicy/

### B. Google Mobile Ads (AdMob)
- **Free-Tier Users:** The standard free tier includes non-intrusive banner advertisements served via the Google Mobile Ads SDK. Google AdMob may collect and process device identifiers (such as the Google Advertising ID), IP addresses, and diagnostic signals in accordance with [Google's Privacy Policy](https://policies.google.com/privacy).
- **Ad-Free & Paid Subscribers:** on paid tiers (Ad-Free Pass $2.99, Individual Pro $0.99/mo, Enterprise $0.50/seat/mo) the app does not request or display ads and does not request ad placements; paid users see no ads. Third-party ad mediation adapter libraries (Meta Audience Network and Unity Ads adapters) are packaged in the application but are not used to request ads. The Google Mobile Ads SDK may still perform initialization or background optimization allowed by the SDK (the manifest enables Google's `OPTIMIZE_INITIALIZATION` / `OPTIMIZE_AD_LOADING` flags), even though no ads are requested or shown to paid users.

### C. Google Play In-App Billing
- Subscription and in-app purchase transactions are processed securely through Google Play In-App Billing. InspectField SafetyLog does not collect, receive, or store your credit card or financial account numbers. Google Play processes purchase history and payment data under the [Google Play Terms of Service](https://play.google.com/intl/en_us/about/play-terms/) and [Google's Privacy Policy](https://policies.google.com/privacy).

### D. Optional Cloud Drive & Webhook Backups
- If you configure Company OAuth, Team Sync, or Google Drive folder exports, data transmission occurs exclusively over HTTPS/TLS to the endpoints or folders that you or your organization explicitly authorize.

---

## 5. Account and Data Deletion (Google Play Compliance)

InspectField SafetyLog and **Hex Engine Labs** are committed to giving you complete ownership and control over your account and data.

### A. How to Request Account & Data Deletion
Users have two straightforward methods to delete their account and associated data:

1. **In-App Deletion (Settings → "Account & Data"):**
   - **"Clear Local Data"** immediately and irreversibly erases local equipment inventories, inspection logs, defect photos, digital signatures, inspector profile, and cached credentials stored on your device. Server-side account data is not affected.
   - **"Delete Account & Data"** requests deletion of your account from the account service (`DELETE /v1/account` on the Cloudflare Worker) and wipes the local on-device data listed above. Server-side records deleted include your stored account credential (email key, PBKDF2 password hash/salt), role record, entitlement records (including lifetime ad-free), purchase-token bindings, your team roster membership, and login-failure counters. A deletion marker derived from a SHA-256 hash of your email is retained for 90 days; authorization snapshots issued before deletion are rejected immediately on every authenticated endpoint and cannot be refreshed. The marker is not cleared by signing in again: a new sign-in starts a fresh account whose session is issued after the marker, so pre-deletion snapshots stay rejected until the marker expires (90 days).
   - **Sign Out** (available in Profile and Settings) clears cached session credentials and authorization snapshots on the device without deleting your data.

2. **Web / External Deletion Request (Without App Installed):**
   - If you have uninstalled the application or wish to submit an account deletion request externally, contact our compliance team directly:
     - **Email:** `hexenginelabs@gmail.com`
     - **Subject:** `InspectField Account Deletion Request`
     - **Required Details:** Provide your Google account email address (or company domain) used during OAuth sign-in and request deletion.
     - **Processing Timeline:** All requests are confirmed within 48 hours and completed within 7 business days.

### B. Types of Data Deleted vs. Kept
- **Data Permanently Deleted:**
   - Local device data: equipment records, inspection checklists, defect observations, defect photos, inspector digital signatures, inspector profile (name, contact information, license numbers), cached session tokens, authorization snapshots, and local secrets.
   - Server-side account data (when you use "Delete Account & Data" or the email request): stored account credential (email key, PBKDF2 password hash/salt), role, entitlement/billing status and purchase-token bindings, team roster membership, and login-failure counters.
- **Data Kept and Retention Period:**
   - Once deleted locally or through account deletion, **no copies of your inspection data are retained on our servers** (0-day retention — inspection records never leave your device unless you configure optional backups).
   - If you purchased a subscription or the Ad-Free Pass, transaction IDs are processed and retained by **Google Play In-App Billing** pursuant to Google's statutory and financial record-keeping obligations. InspectField SafetyLog does not collect or retain payment card information.
   - Cloudflare may retain short-lived edge logs/rate-limit counters under its own policy; see Section 4.A.

### C. Data Export & Portability
- Before requesting account deletion, you may export your inspection history and equipment logs in standard PDF format via the **Reports** tab in the app.

---

## 6. Children's Privacy
InspectField SafetyLog is designed for commercial facility safety managers, technicians, and compliance officers (ages 18 and older). We do not knowingly collect personal information from children under 13.

---

## 7. Changes to This Privacy Policy
We may periodically update this Privacy Policy to reflect application updates or regulatory requirements. Any modifications will be posted within the Application settings and on the hosted policy URL.

---

## 8. Contact & Compliance Inquiries
If you have questions regarding this Privacy Policy or your data protections, please contact Hex Engine Labs:
- **Publisher:** Hex Engine Labs
- **Email:** `hexenginelabs@gmail.com`
- **Application:** InspectField SafetyLog – Settings > Regulatory & Privacy
