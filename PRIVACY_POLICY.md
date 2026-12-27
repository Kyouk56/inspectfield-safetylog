# Privacy Policy for InspectField – Equipment SafetyLog

**Effective Date:** October 22, 2026  
**Last Updated:** December 27, 2026  
**Application ID:** `com.safetylog.inspection.app`  
**Publisher:** Hex Engine Labs  
**Contact:** hexenginelabs@gmail.com

---

## 1. Overview & Local-First Philosophy
InspectField SafetyLog ("the Application") is an offline-capable, local-first commercial life safety compliance utility built for fire safety inspectors, facility managers, and safety compliance officers.

We believe that your facility's safety records belong to you. By default, **all inspection logs, equipment registries, technician digital signatures, defect tags, and audit histories are stored directly and exclusively on your local device** using an encrypted Room database and Android Keystore-backed encryption. We do not sell, rent, or monetize your personal or inspection data.

---

## 2. Information We Collect and How We Use It

### A. Information Stored Locally on Your Device
- **Equipment Asset Data:** Tag IDs, serial numbers, equipment types, physical location descriptions, and inspection frequency protocols (NFPA 10, NFPA 25, NFPA 72, OSHA 1910.151).
- **Inspection Checklists & Records:** Passed/Deficient verification responses, pressure gauge readings, tamper seal observations, defect descriptions, and timestamps.
- **Digital Signatures:** Touch-drawn digital inspector signatures collected on-device, attached to locally generated PDF reports.
- **Inspector Profile Metadata:** Inspector name, company name, certification license numbers (e.g. NICET, State Fire Marshal), and contact email/phone for display on generated PDF inspection reports.

### B. Device Permissions & Hardware Access
- **Photos (System File Picker, No Camera Permission):**  
  The Application does not request `android.permission.CAMERA`. Photos are attached only when you choose an existing image through the Android system file picker, and are copied into local app storage. Photos are never uploaded to advertising networks.
- **Notifications (`android.permission.POST_NOTIFICATIONS`):**  
  Used solely to display high-importance scheduled inspection due-date reminders that you configure. We do not send marketing, promotional, or remote push tracking notifications.
- **Exact Alarms (`android.permission.SCHEDULE_EXACT_ALARM`):**  
  Used to trigger calendar-precise reminder alarms for recurring NFPA/OSHA inspection schedules (monthly, quarterly, semi-annual, annual). The alarm manager schedules are calculated on-device.
- **Device Reboot (`android.permission.RECEIVE_BOOT_COMPLETED`):**  
  Used solely to restore your scheduled inspection alarms in the system `AlarmManager` after your device restarts so compliance due dates are not missed.
- **Device Calendar (Zero-Permission Intent):**  
  When you tap "Add to Device Calendar", the application launches your device's native Calendar app via Android's standard `ACTION_INSERT` contract with pre-populated event details and recurrence rules (`RRULE`). The Application does **not** read your calendar or request calendar permissions.

---

## 3. Cryptographic Security & Android Keystore
- **Android Keystore MasterKey:**  
  Authentication tokens, session hashes, and sensitive secrets are encrypted using AES-256-GCM keys held in the Android Keystore. On devices with a hardware keystore (TEE or StrongBox HSM) the keys stay in hardware and are not exportable; on devices without one, including many emulators, the Android Keystore software implementation protects them.
- **Crash Log Vault:**  
  Application crash logs and diagnostic traces are encrypted and stored in a private local vault (`CrashLogVault`). Cloud telemetry dispatch is strictly **opt-in** and disabled by default. You can inspect or clear crash traces at any time in Settings.

---

## 4. Third-Party Services & Sub-Processors

### A. Google Mobile Ads (AdMob)
- **Free-Tier Users:** The standard free tier includes non-intrusive banner advertisements served via the Google Mobile Ads SDK. Google AdMob may collect and process device identifiers (such as the Google Advertising ID), IP addresses, and diagnostic signals in accordance with [Google's Privacy Policy](https://policies.google.com/privacy).
- **Ad-Free & Paid Subscribers:** On paid tiers (Ad-Free Pass $2.99, Individual Pro $0.99/mo, Enterprise $0.50/seat/mo) the app does not display banner ads, does not initialize the Google Mobile Ads SDK and does not request ad placements. Third-party ad mediation adapter libraries (Meta Audience Network and Unity Ads adapters) are packaged in the application but are not used to request ads on paid tiers.

### B. Google Play In-App Billing
- Subscription and in-app purchase transactions are processed securely through Google Play In-App Billing. InspectField SafetyLog does not collect, receive, or store your credit card or financial account numbers. All financial transactions are subject to the [Google Play Terms of Service](https://play.google.com/intl/en_us/about/play-terms/).

### C. Optional Cloud Drive & Webhook Backups
- If you configure Company OAuth, Team Sync, or Google Drive folder exports, data transmission occurs exclusively over HTTPS/TLS to the endpoints or folders that you or your organization explicitly authorize.

---

## 5. Account and Data Deletion (Google Play Compliance)

InspectField SafetyLog and **Hex Engine Labs** are committed to giving you complete ownership and control over your account and data.

### A. How to Request Account & Data Deletion
Users have two straightforward methods to delete their account and associated data:

1. **In-App Immediate Deletion:**
   - Open **InspectField SafetyLog**.
   - Navigate to **Settings** > **Storage & Privacy Vault**.
   - Tap **"Clear All Local Data & Reset Identity Vault"**. This will instantly and irreversibly erase all local equipment inventories, inspection logs, defect photos, digital signatures, and cached credentials from your device's local storage.
   - To revoke OAuth credentials: Go to **Profile** > Tap **"Sign Out & Revoke Credentials"**.

2. **Web / External Deletion Request (Without App Installed):**
   - If you have uninstalled the application or wish to submit an account deletion request externally, contact our compliance team directly:
     - **Email:** `hexenginelabs@gmail.com`
     - **Subject:** `InspectField Account Deletion Request`
     - **Required Details:** Provide your Google account email address (or company domain) used during OAuth sign-in and request deletion.
     - **Processing Timeline:** All requests are confirmed within 48 hours and completed within 7 business days.

### B. Types of Data Deleted vs. Kept
- **Data Permanently Deleted:**
  - Account profile records, technician name, contact information, and license numbers.
  - Cached OAuth bearer tokens, session identifiers, and hardware security hashes.
  - Equipment records, inspection checklists, defect observations, and inspector digital signatures.
- **Data Kept and Retention Period:**
  - Because InspectField SafetyLog operates on a local-first architecture, once deleted locally or revoked via email, **no copies of your inspection data are retained** on our servers (0-day retention).
  - If you purchased a subscription or the Ad-Free Pass, transaction IDs are processed and retained by **Google Play In-App Billing** pursuant to Google's statutory and financial record-keeping obligations. InspectField SafetyLog does not collect or retain payment card information.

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
