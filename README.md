# Shomer Email (D-Mail)

The email app of the Shomer ROM for the TCL Flip 2 (4058G, Android 11): an IMAP/SMTP
client made for the D-pad and softkeys, with no Google services. It is a modified version
of [D-Mail (Shtigletz)](https://github.com/theOnionsAreWatching/Shtigletz) by
theOnionsAreWatching.

## Editions and package names

One codebase builds four editions (Gradle product flavors, dimension `policy`). Each
installs side by side with its own accounts and cache. What each may do is fixed at
compile time in `app/src/<flavor>/java/com/shomer/email/FlavorConfig.kt`.

| Edition | Flavor / package | Attachment bytes | Images in text view | Remote images in HTML view |
| --- | --- | --- | --- | --- |
| **D-Mail Kosher** | `kosher` / `com.shomer.email` | Never downloaded; metadata only | Not available | Not available |
| **D-Mail Plus** | `plus` / `com.shomer.email.plus` | Open, save or send on request | Not available | Not available |
| **D-Mail Pro** | `pro` / `com.shomer.email.pro` | Open, save or send on request | Fetched by the app after opt-in; shown inline | Fetched by the app after opt-in, within message limits |
| **D-Mail Max** | `gefilte` / `com.shomer.email.gefilte` | Open, save or send on request | Fetched by the app after opt-in; shown inline | Fetched by the app after opt-in, within message limits |

Kosher and Plus always present text. Pro and Max offer four reader modes:
text only; text with images loaded on request; formatted text with embedded
images loaded automatically and external images on request; and formatted
text with automatic embedded/external images. The last mode requires explicit
consent because external images can tell a sender when mail was opened.
An upgrade never changes an existing reader preference to automatic external
images. A one-message approval never carries over to the next message.
Links do not navigate automatically. Long messages open with the available current
text and the newest three clearly identified prior messages; older history is
available in sections where retained, without changing the original server mail.
A partial body or missing parts are explicitly identified. A complete plain-text
alternative remains readable when formatted content is oversized. Image previews
stream to temporary storage and are sampled for the display rather than loading
full-size sources into memory. Larger originals and attachments can be saved
explicitly subject to available storage; progress and cancellation are available.
The WebView receives only locally prepared images; its own networking,
JavaScript and file/content access stay off. The four-edition privacy suite gates future
CI builds and releases; see [BUILDING.md](BUILDING.md).

## Features

- Several IMAP/SMTP accounts, provider presets (Gmail, Outlook, Yahoo, iCloud, AOL),
  credentials in Keystore-backed encrypted storage
- Folders, move between folders, offline cache of lists and bodies, paging
- Optional new-mail check in the background (envelope data only)
- Compact account and Inbox lists, dedicated folder navigation, a categorized Settings screen,
  keypad-first softkeys, text size, themes, reading colors and fonts
- Provider-led account setup with explicit local validation and connection testing;
  a lightweight reply editor with a read-only expandable quote preview
- Added for Shomer: T9 search on the message list, search within the selected folder (server IMAP
  search plus the offline cache), per-account signature, To/Cc picker from the phone's
  contacts with a T9 filter, conversation view, mark all read and multi-select actions,
  Drafts and Outbox, a recoverable copy of sent mail pending verified filing in IMAP Sent, and (in the
  attachment editions only) hold OK in the message body to record a voice note

**Sending and recovery.** More → Outbox opens a local, account-specific
mailbox (not an IMAP folder). Open any pending message to read its complete
text, recipients and permitted attachments. Cancel a not-yet-handed-off
send, retry a definitely failed send, or explicitly retry an uncertain send
with a duplicate warning. D-Mail freezes the original Message-ID and MIME,
checks for an exact Sent copy before an uncertain retry, and never retries
uncertain SMTP automatically. A missing Sent copy cannot prove non-delivery.
SMTP-accepted messages stay in Outbox until their Sent filing is confirmed;
retrying filing never sends again. Older staged Sent copies remain recoverable.
The Drafts menu offers unfinished recovered edits without replacing the saved
draft until you save them. Opening an unread message updates the cached
read flag and locally adjusted unread count immediately; its exact flag
change is synchronized with IMAP in the background. Unverified counts remain
marked as such.
See [Flip 2 acceptance](docs/FLIP2-ACCEPTANCE.md).

## ROM requirements

- All four package IDs above are ordinary Android apps. No default role, platform signing, or
  `privapp-permissions` XML entry is required. Android Keystore must be available for account credentials.
  IMAP/SMTP connection and certificate validation use the configured server and Android networking.
- Contacts permission is optional for local names and recipient picking. Allow notifications on Android
  13+ if using optional new-mail alerts. Microphone permission is only used for voice notes in Plus,
  Pro, and Max; Kosher does not request it. Keep the Android document picker available where an edition
  supports attachment import/export. Do not expose attachment or mail access to other apps by default.
- **Soft keys are device-dependent.** The supplied Flip profiles map Android keycodes 1 and 2 to left and
  right, and Automatic also recognizes standard `SOFT_LEFT` and `SOFT_RIGHT`. Reported model names,
  keycodes, and lid behavior can differ by firmware. If the observed mapping differs, learn both keys in
  **Settings → Soft keys → Custom** and inspect the device report before including a ROM profile.
  D-pad focus and the visible actions are the fallback; platform signing does not fix a keymap.

## Building

Needs JDK 17, the Android SDK (compileSdk 34) and Gradle 8.7 (the repo has no Gradle
wrapper).

```
gradle assembleKosherRelease    # app/build/outputs/apk/kosher/release/app-kosher-release(-unsigned).apk
gradle assembleRelease          # all four editions
gradle assembleKosherDebug      # debug build of the main edition
```

Release signing reads `KEYSTORE_FILE` (default `/tmp/release.keystore`),
`KEYSTORE_PASSWORD`, `KEY_ALIAS` and `KEY_PASSWORD`; without them release APKs are
unsigned. More in [BUILDING.md](BUILDING.md).

**Android end-to-end checks** builds all four debug editions and runs their stock unit/privacy suites.
On a clean Android 11 emulator it launches each edition with networking off and verifies the provider/basic
setup flow, required-field focus, mailbox, reader, quote, composer, and physical keypad navigation using
synthetic fixtures. It does not create real accounts, send mail, test a real server, sign for release,
or publish.

## Credits and license

Based on [D-Mail / Shtigletz](https://github.com/theOnionsAreWatching/Shtigletz),
Copyright (c) 2026 theOnionsAreWatching, modified by Shomer in 2026. Licensed under the
[PolyForm Noncommercial License 1.0.0](LICENSE.md): use, copying and changes are allowed
for noncommercial purposes only; upstream states that selling it or any commercial use
needs written permission from the copyright holder. See [NOTICE](NOTICE) and
[THIRD-PARTY-NOTICES.md](THIRD-PARTY-NOTICES.md).

Required Notice: Copyright (c) 2026 theOnionsAreWatching (https://github.com/theOnionsAreWatching)
