# Shomer Email (D-Mail)

The email app of the Shomer ROM for the TCL Flip 2 (4058G, Android 11): an IMAP/SMTP
client made for the D-pad and softkeys, with no Google services. It is a modified version
of [D-Mail (Shtigletz)](https://github.com/theOnionsAreWatching/Shtigletz) by
theOnionsAreWatching.

## Editions and package names

One codebase builds four editions (Gradle product flavors, dimension `policy`). Each
installs side by side with its own accounts and cache. What each may do is fixed at
compile time in `app/src/<flavor>/java/com/shomer/email/FlavorConfig.kt`.

| Flavor | App name | Package | Attachments | Images |
| --- | --- | --- | --- | --- |
| `kosher` (main) | D-Mail Kosher | `com.shomer.email` | never downloaded | never |
| `plus` | D-Mail Plus | `com.shomer.email.plus` | open / save / send | never |
| `pro` | D-Mail Pro | `com.shomer.email.pro` | open / save / send | on request, fetched by the app |
| `gefilte` | D-Mail Max | `com.shomer.email.gefilte` | open / save / send | on request, loaded by the WebView |

In every edition message bodies are shown as plain text by default, remote content never
loads on its own, and links never open by themselves. The enforcement lives in
`mail/BodyExtractor.kt` and `ui/SafeWebView.kt`; do not weaken those files.

## Features

- Several IMAP/SMTP accounts, provider presets (Gmail, Outlook, Yahoo, iCloud, AOL),
  credentials in Keystore-backed encrypted storage
- Folders, move between folders, offline cache of lists and bodies, paging
- Optional new-mail check in the background (envelope data only)
- Softkey labels, text size, themes, reading colors and fonts
- Added for Shomer: T9 search on the message list, search of all mail (server IMAP
  search plus the offline cache), per-account signature, To/Cc picker from the phone's
  contacts with a T9 filter, conversation view, mark all read and multi-select actions,
  Drafts and Outbox, a copy of each sent mail saved in the IMAP Sent folder, and (in the
  attachment editions only) hold OK in the message body to record a voice note

## Building

Needs JDK 17, the Android SDK (compileSdk 34) and Gradle 8.9 (the repo has no Gradle
wrapper; CI uses `gradle-version: '8.9'`).

```
gradle assembleKosherRelease    # app/build/outputs/apk/kosher/release/app-kosher-release(-unsigned).apk
gradle assembleRelease          # all four editions
gradle assembleKosherDebug      # debug build of the main edition
```

Release signing reads `KEYSTORE_FILE` (default `/tmp/release.keystore`),
`KEYSTORE_PASSWORD`, `KEY_ALIAS` and `KEY_PASSWORD`; without them release APKs are
unsigned. More in [BUILDING.md](BUILDING.md).

## Credits and license

Based on [D-Mail / Shtigletz](https://github.com/theOnionsAreWatching/Shtigletz),
Copyright (c) 2026 theOnionsAreWatching, modified by Shomer in 2026. Licensed under the
[PolyForm Noncommercial License 1.0.0](LICENSE.md): use, copying and changes are allowed
for noncommercial purposes only; upstream states that selling it or any commercial use
needs written permission from the copyright holder. See [NOTICE](NOTICE) and
[THIRD-PARTY-NOTICES.md](THIRD-PARTY-NOTICES.md).

Required Notice: Copyright (c) 2026 theOnionsAreWatching (https://github.com/theOnionsAreWatching)
