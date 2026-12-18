# Wapp — MTN Mobile Money (*171#) Agent Ledger & USSD Automation

Wapp is an Android application built with Kotlin, Material 3, Room, and Firebase (Auth + Firestore) for Ghana Mobile Money agents running MTN `*171#` USSD operations safely and tracking business transactions.

## Core Capabilities

- **Guided `*171#` USSD Automation**: Supports `Cash In`, `Cash Out`, `Airtime`, `Pay Merchant`, and customizable `*171#` / custom USSD sequences (`UssdAccessibilityService` + `UssdEngineStateMachine`).
- **Strict PIN & Passcode Isolation**: Automation always pauses at `<pin>`, `<manual>`, and `<reference>` steps. Wapp never reads, stores, logs, exports, or syncs MoMo PINs.
- **Pesewas-Safe Ledger (`Long`)**: All financial amounts are parsed, summed, filtered, and validated in integer pesewas (`Long`) via `InputValidator` — never `Float` or `Double`.
- **Multi-SIM & Contacts Directory**: Pre-selects preferred SIM slot (`SimSlotHelper`), saves frequent customer/merchant numbers in Room, and provides inline autocomplete and picker selection (`ContactsActivity`).
- **Multi-Period Limits & Alerts**: Configurable per-transaction, daily, weekly, and monthly GHS caps per transaction type (`LimitsActivity`, `LimitRepository`) with `Warn` or `Hard Block` enforcement, vibration/sound feedback, and Android notifications (`WappNotificationHelper`).
- **Google Sign-In, Business Workspaces & RBAC**: Credential Manager Google Sign-In (`LoginActivity`), multi-business Admin/Operator workspaces (`BusinessSetupActivity`, `UserManagementActivity`, `ProfileActivity`), and zero-trust Firestore Security Rules (`firestore.rules`).
- **App Lock & Biometric Security**: Local PBKDF2 passcode + `BiometricPrompt` + inactivity auto-lock (`LockActivity`, `LockSettingsActivity`, `AppLockManager`), plus conditional `FLAG_SECURE` on physical devices (`DisplaySecurityHelper`).
- **Receipts, Reports, Cloud Sync & JSON Backups**:
  - Plain-text and A4 PDF receipts with step audit trail and manual `UNKNOWN` resolution (`TransactionDetailActivity`, `ReceiptGenerator`).
  - Period analytics (`Today`, `This Week`, `This Month`, `All Time`) and zero-permission SAF/FileProvider CSV & A4 PDF exports (`ReportsActivity`, `ReportExportGenerator`).
  - Bidirectional Room ↔ Firestore sync (`CloudSyncRepository`) and versioned local JSON snapshot export/restore (`SyncBackupActivity`, `BackupManager`).

---

## Physical Device Setup (Android 13+)

> **Note:** Real `*171#` USSD dialing requires physical cellular carrier SIM hardware and cannot execute inside an Android emulator.

1. Install the signed APK on your Android phone.
2. Grant **Phone** (`CALL_PHONE`, `READ_PHONE_STATE`) and **Notifications** (`POST_NOTIFICATIONS`) permissions when prompted.
3. If sideloaded as an APK on Android 13+, open **App Info → ⋮ (top-right menu) → Allow restricted settings**.
4. Open **Settings → Accessibility → Wapp USSD Automation** and toggle it **On** (also accessible from the in-app **Setup & User Guide** screen).
5. Ensure Google Sign-In SHA-1/SHA-256 fingerprints are registered in Firebase Console for release/debug builds.

---

## Architecture & Security

- **Local Persistence (`WappDatabase`, Room v2)**: Offline-first entities for `workflows`, `transactions`, `transaction_responses`, `app_settings`, `contacts`, `transaction_limits`, `users`, `businesses`, `memberships`, `audit_logs`, and `backup_records`.
- **Cloud Persistence (`firestore.rules`, `firebase-blueprint.json`)**:
  - Named Firestore database (`ai-studio-android-wapp-...`) scoped to `/businesses/{businessId}/...`.
  - Strict membership (`isActiveBusinessMember`) and permission (`canViewHistory`, `canEditCustomUssd`, `canManageSettings`) enforcement, immutable audit logs, and payload schema/key whitelisting.
- **Zero Broad Storage Permissions**: All CSV, PDF, and JSON exports use Android Storage Access Framework (`CreateDocument` / `OpenDocument`) and `FileProvider` (`cacheDir/receipts`).

---

## Running Automated Verification

- **Android Unit & Robolectric Regression Suite (All 7 Phases)**:
  ```bash
  ./gradlew :app:testDebugUnitTest
  ```
- **Firestore Security Rules Emulator Tests**:
  ```bash
  FIRESTORE_EMULATOR_HOST="127.0.0.1:8085" node --test firestore.test.js
  ```
