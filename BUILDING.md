# Building D-Mail

(Developer notes.)

## Verify an exact candidate

**Android end-to-end checks** is read-only. It runs the four-edition unit/privacy suite and builds debug APKs, then verifies offline account-setup validation for each on Android 11. It accepts no release credentials, does not upload APKs, and cannot publish a release. Run it from Actions when it is enabled.

For local verification use JDK 17, Android platform 34, Android Build Tools
34.0.0, and checksum-verified Gradle 8.7. There is no Gradle wrapper in this repo.

```sh
unset KEYSTORE_FILE KEYSTORE_PASSWORD KEY_ALIAS KEY_PASSWORD
gradle --no-daemon :app:testKosherDebugUnitTest :app:testPlusDebugUnitTest \
  :app:testProDebugUnitTest :app:testGefilteDebugUnitTest :app:assembleDebug :app:assembleRelease
```

Check the APK package IDs and file hashes for that exact tree. Use the
Flip 2 acceptance checklist before any production signing. Signing and
distribution remain separate choices. Do not automate those steps from the test workflow.

## Flavors

`app/build.gradle.kts` defines four product flavors (dimension `policy`):
kosher, plus, pro, gefilte. Each has its own `applicationId`, display name
(via `resValue`), and a `FlavorConfig.kt` in `app/src/<flavor>/java/…`
declaring compile-time capabilities (`ATTACHMENTS`, `IMAGES`,
`WEBVIEW_IMAGES`). Privacy enforcement lives in `mail/BodyExtractor.kt`,
`ui/ReadPrivacyPolicy.kt`, `ui/SafeWebView.kt` and the per-message reader state.
`EditionPrivacyTest` checks compile-time capabilities, metadata-only handling of
blocked MIME parts, opt-in defaults, and isolation between messages. It is not
a device-level WebView or IMAP integration test.

## Adding a soft-key device profile

Users generate a report via Settings → "Soft-key report for this device"
(appears after they learn keys via Settings → Soft keys → Custom). Paste the
`<profile … />` line from the report into
`app/src/main/res/xml/softkey_profiles.xml`.

## Package names

kosher `com.shomer.email` (the main edition), plus `com.shomer.email.plus`,
pro `com.shomer.email.pro`, gefilte (D-Mail Max) `com.shomer.email.gefilte`.
The Kotlin namespace is `com.shomer.email`.
