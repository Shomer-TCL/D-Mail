# Building D-Mail

(Developer notes.)

## CI

When GitHub Actions is enabled, `.github/workflows/build.yml` first runs a
mandatory four-edition `EditionPrivacyTest` matrix. If any edition fails, no
APK job, signing step, or release upload runs.

- After the gate passes: **debug APKs** for all four flavors, as an Actions artifact.
- With signing secrets configured: signed **release APKs** for all four.
- Pushing a tag starting with `v` (e.g. `v0.7.1`) publishes a GitHub Release
  with `D-Mail-Kosher-…`, `D-Mail-Plus-…`, `D-Mail-Pro-…`, and
  `D-Mail-Max-…` APKs attached automatically.

Signing secrets (repo Settings → Secrets and variables → **Actions**):

| Secret | Value |
| --- | --- |
| `KEYSTORE_BASE64` | `base64 -w0 your.keystore` |
| `KEYSTORE_PASSWORD` | keystore password |
| `KEY_ALIAS` | key alias |
| `KEY_PASSWORD` | key password |

## Local build

`gradle assembleDebug` with JDK 17, the Android SDK (compileSdk 34) and Gradle 8.9
(there is no Gradle wrapper in this repo).
Per-flavor: `gradle assembleKosherDebug`, `assembleProRelease`, etc.

The same gate can be run locally with Gradle 8.9 before building:

```sh
DMAIL_EXPECTED_EDITION=kosher gradle :app:testKosherDebugUnitTest --tests '*EditionPrivacyTest'
DMAIL_EXPECTED_EDITION=plus gradle :app:testPlusDebugUnitTest --tests '*EditionPrivacyTest'
DMAIL_EXPECTED_EDITION=pro gradle :app:testProDebugUnitTest --tests '*EditionPrivacyTest'
DMAIL_EXPECTED_EDITION=gefilte gradle :app:testGefilteDebugUnitTest --tests '*EditionPrivacyTest'
```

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
