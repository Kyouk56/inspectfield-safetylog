# Google Play Store Listing Metadata

## 1. Core Listing Assets

| Field | Character Limit | Proposed Content | Length |
| :--- | :--- | :--- | :--- |
| **App Title** | 30 chars max | `SafetyLog: Fire & Safety Audit` | 30 chars |
| **Short Description** | 80 chars max | `Track fire extinguisher & safety equipment inspections. Export signed audit PDFs` | 80 chars |
| **Developer / Publishing Name** | N/A | `Hex Engine Labs` | - |
| **Developer Contact Email** | N/A | `hexenginelabs@gmail.com` | - |
| **Privacy Policy URL** | N/A | `https://kyouk56.github.io/inspectfield-safetylog/` | - |
| **Account Deletion URL** | N/A | `https://kyouk56.github.io/inspectfield-safetylog/#account-deletion` | - |
| **Package Name / App ID** | N/A | `com.safetylog.inspection.app` | - |

---

## 2. Full Description (4,000 characters max)

```text
SafetyLog is a standalone, local-first commercial compliance utility built specifically for fire safety technicians, facility managers, and safety compliance officers. Streamline routine periodic inspections for fire extinguishers, emergency eye-wash stations, AED units, and life-safety equipment without requiring internet connectivity or cloud accounts.

KEY FEATURES:

✔ LOCAL-FIRST & OFFLINE-READY
Perform inspections in basements, mechanical rooms, remote job sites, and industrial warehouses without a cellular or Wi-Fi connection. All records and signatures remain stored locally in the app's private storage on your device (optional sign-in enables team roles and Play subscription entitlement checks).

✔ NFPA 10 COMPLIANCE CHECKLIST
Standard 5-point life safety verification:
1. Pressure gauge indicator in the operable green zone
2. Hose, horn, and discharge nozzle free of cracks or blockages
3. Safety pull pin seated with tamper seal intact
4. Legible operating instructions and hazard rating signage
5. 36-inch clear unobstructed physical access

✔ DIGITAL TECHNICIAN SIGNATURES
Collect and bind verified digital touch signatures directly on-site with an intuitive built-in signature pad.

✔ SIGNED AUDIT PDF EXPORTS
Generate professional US Letter compliance reports on-device using Android's native PDF engine. Includes facility metadata, technician credentials (NICET / State Cert #), timestamps, color-coded status badges (PASSED / DEFICIENT), defect notes, and embedded signature blocks ready for immediate email or cloud dispatch.

✔ ASSET MANAGEMENT & AUDIT LOGS
Easily register commercial fire extinguishers (ABC Dry Chemical, CO2, Class K, Clean Agent), AED stations, and safety kits with Tag IDs, location descriptions, and serial numbers. View historical inspection logs per asset.

✔ FREEMIUM SIMPLICITY
Perform unlimited inspections free and register up to 5 new safety assets per calendar month, or upgrade to SafetyLog Pro for unlimited asset registrations and commercial reporting.
```

---

## 3. Categorization & Keywords

- **Primary Category**: Business / Productivity / Tools
- **Content Rating**: Everyone
- **Target Audience**: Safety Technicians, Facility Maintenance Engineers, EHS Managers, Property Managers, Fire Marshals
- **Target Keywords Indexed**:
  - `fire extinguisher inspection`
  - `safety audit log`
  - `NFPA compliance app`
  - `equipment inspection report`
  - `facility safety log`
  - `safety compliance PDF`

---

## 4. Release Notes / What's New (v1.0.26 - Build 29)

- Free tier corrected: unlimited inspections, up to 5 new asset registrations per calendar month (Pro: unlimited assets)
- Verified Owner accounts now default to the Owner role and can preview lower roles in Settings > Role Preview
- Fixed the Role & Permissions dialog and equipment permissions so standard free users can register assets again
- Asset registration quota is enforced when registering a new asset, with an upgrade prompt at the monthly limit
