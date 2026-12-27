# D-Mail acceptance on the Flip 2

Use a spare 240×320 Flip 2, test accounts, and synthetic mail. Run the
keypad checks with softkeys both enabled and disabled, with no touchscreen.

- Start each edition from empty app data and open a real test message. Upgrade
  an affected v3 install and check draft files, cached messages, and Outbox.
- Hold Down through viewport edges; refresh or complete a search while a
  key is held. A changed row must not open on release. Back from the reader
  should restore the same row. Check Reply, Actions, view modes, and links.
- Switch folders during a refresh, and return to a folder rebuilt by the
  server. Verify overlapping UIDs do not mix accounts, folders, or bodies.
  Move/delete with unrelated mail already marked deleted, and with no Trash
  or no targeted-delete capability. Unrelated mail must stay intact.
- Use two same-name attachment parts across folders/accounts. Interrupt a
  download, restart, and check the exact bytes. Back out of removing a
  saved draft attachment; reopen and verify it. Try composing, flipping
  shut and reopening while the wheel is moving or attachment import runs.
- Test Reply-To and Reply all, including own-Sent and duplicate addresses;
  check that an uncached forward fails clearly and that text-only
  forwarding tells you what won't be included. Test Android Share in the
  attachment editions, and that Kosher never offers attachment bytes.
- With a synthetic SMTP server, force pre-submission failure, loss of the
  final response, and successful acceptance. Only the first is safe to retry
  automatically. Edit/delete over reconnect; stop/reopen during attempted
  send. Failed Sent filing should be retryable without resending the mail.
- Deliver more than ten mails between checks. Test notification permission
  denial and channel blocking, then re-enable. Verify server authentication
  failure, no network, and failed read or star updates have useful feedback.

## Second-pass checks

- In a conversation with the newest message read and an older message unread,
  hold OK on the group. Choose one message via the opened conversation, or
  explicitly select all. Verify that no single-message action silently operates
  on the representative of a group.
- Page older while another client expunges an earlier message, and refresh after
  another client moves a cached message away. Confirm no repeated page and no
  ghost inside the refreshed UID range; go offline and check older cached rows
  are still present. Search a folder with over 100 hits; the cap is disclosed
  and the regular older-mail button is not offered in Search.
- Hold or cancel the Send softkey, then tap it normally. Only a normal release
  opens the review. Check sender/To/Cc, initial focus on Keep editing, Back
  preservation, and no send on a stale review.
- Select Next by D-pad and press OK repeatedly; ensure focus stays on Next.
  Check Previous and Back from the second/third message. Check the correct
  message or conversation regains focus even after unread order changes.
- On a large cached mailbox, type T9 digits rapidly while refreshing. Try a
  Hebrew/Yiddish sender, an email containing a literal 1, and multiword English.
  Press Folders on slow networking, then move elsewhere; no stale picker
  should appear. Reopen saved folders offline and refresh the list deliberately.
- Save and edit a draft using a test server with missing APPENDUID, lost APPEND
  acknowledgement and unavailable exact deletion. Check local text stays
  intact and Draft sync makes the server state visible; retry must not blindly
  duplicate an unconfirmed APPEND.

## Third and fourth passes

- Search a synthetic IMAP server that returns NO or BAD for SEARCH. Cached
  matches must remain clearly labeled. Verify no client-side BODY or attachment
  fetch starts; successful server search only retrieves matching envelopes.
- Seed two separate mail threads with identical subjects but unrelated
  Message-IDs. Hold OK on either: actions must never include the other thread.
  Keep a real In-Reply-To/References thread grouped, even with subject edits.
- Remove an account first with a local draft, recovered edit or pending send,
  then while Sent filing is still pending. Check that the app reports what's
  blocking removal instead of deleting the unsent mail. Check another account
  remains untouched. Tap an old notification for the removed account; no other
  account's inbox should open.
- Reorder accounts while unread counts are delayed. Return to the chooser and
  confirm focus and the eventual count both belong to the same account.
- On a recording-enabled edition, tap OK briefly with microphone permission
  off: no prompt. Hold OK, cancel or close the flip, then reopen: no voice note
  is attached. Hold beyond 30 seconds and verify recording stops. Test a normal
  matching hold and release; verify one playable attachment.
- Open Actions → Message details without a touchscreen. Check the actual
  sender and routing headers, full recipient fields, and account. In Kosher
  and Plus, arrow past the reader date without landing on an inactive action.
- Leave the Actions menu open as automatic mark-as-read finishes, then choose
  the visible mark action. It should do what it said, without reversing it.
  With offline, bad sign-in and server-deleted mail, check distinct body
  messages and an actionable Retry when applicable. In Pro/Max, switch View
  mode in Actions and check both the rendered body and header label.
- On slow attachment downloads, repeat Open/Save, then leave the reader.
  No stale chooser should open, no simultaneous duplicate save should start,
  and successful Save should identify the published filename.
- Open a mailto link with encoded address and body, and check the draft (not
  the Outbox) receives what you reviewed. Reject unsupported or malformed
  recipient headers instead of opening a deceptively different draft.
- In a filtered inbox, choose Mark all read. The confirmation should name
  the exact account and folder and make clear it includes unseen-on-screen
  rows. Cancel from the keypad and verify no flags changed. Start Move on
  slow networking, then leave the inbox; no late destination picker should open.

## Reader, draft save, setup, and background status

- Open a synthetic message with oversized text, many MIME parts, and many
  large inline images. Keep the handset usable and show that some content was
  omitted. In Pro/Max exercise all four modes; formatted mode automatically
  loads embedded rasters only, and the fourth mode requests explicit consent
  before loading external images. Cancel that consent from the keypad, then
  accept it deliberately. Try repeated Load images, switch messages or view
  modes during loading, and verify no older image result appears in the new view.
  Kosher and Plus must retain their existing image restrictions.
- On an upgraded existing installation, confirm accounts, cached mail, drafts,
  outbox, signature, settings, and reader-mode preference remain present. Verify
  that existing text or formatted mode does not silently enable automatic
  external images. Test the compact account/Inbox rows, direct menu and folder
  return position; verify Back always returns to the originating screen.
- Save a draft with large local test attachments on slow storage. Verify that
  Saving is visible, Back cannot silently discard the only recovery copy, and
  leaving or recreating the activity does not create duplicate drafts. Force a
  storage failure and reopen the recovery without losing text or attachments.
- Start an account connection test, then flip closed or back out. No abandoned
  result should save an account. With a delayed test double, changing inputs
  after the snapshot invalidates the result. Reopen an account with custom
  ports on known provider hosts and verify those settings are preserved.
- Open Settings → Background check status with one working test account and
  one that needs a new password. Verify each last successful check remains
  distinct from failures, Android notification blocks, app opt-out, and a
  successful check that found no new mail. No subject, sender, or server
  error text should appear in the status history.

## Draft Send, paging, notification batches, and Sent filing

- Open one saved draft in two editor sessions. Save a newer revision in one,
  then try Send from the older session. It must stay open without queuing the
  stale draft or deleting the newer revision. Normal Send still works for
  the current revision.
- With a delayed IMAP fixture, press Next/Previous repeatedly on uncached
  messages, then back out or flip shut. Verify only the latest queued body
  load starts after the single in-flight request, and no old result changes
  the visible message or quietly marks old mail as read.
- Deliver enough mail to span multiple notification checks. Verify the
  summary merges unseen items per account without alerting again for old
  ones, and does not resurrect dismissed/tapped summaries. Disable mail
  alerts and verify privacy and retry behavior during the transition.
- For outgoing mail, test a verified exact live Message-ID in Sent, a
  different returned header, a deleted exact candidate, and an incomplete
  or rejected server search. Only a real exact copy or confirmed APPEND
  retires the local Sent copy. None of these cases resends the email.
- Start a slow contact search in To, then move to Cc, open Send review, or
  leave the composer. Only the latest request in the active Compose window
  may open a picker or change the intended recipient field.

## Account-scoped Outbox, compose launch, notification membership, and Move

- Open More → Outbox on account A with queued messages on accounts A and B.
  The menu count, rows, sender, and Send all count should refer to A. A tap
  on Send all must not reschedule B. Previously queued jobs for B follow
  their own state; this is not a pause for B's Outbox.
- More → Outbox opens a mailbox-sized account-scoped list, not a server
  folder. Navigate long lists and full native detail using the D-pad.
  Open an uncertain synthetic row; scroll its long body, copy all text,
  save text, and inspect allowed attachments. Confirm other accounts' rows
  are absent. Cancel duplicate-warning (no attempt), then authorize one
  retry and cancel before handoff if possible. Confirm Sent verification
  checks the frozen Message-ID and no automatic SMTP retry after uncertainty.
  An accepted row remains available until Sent filing is confirmed; retrying
  filing never resubmits SMTP. Legacy staged copies remain recoverable.
- With exactly one cached unread INBOX message and the server disconnected,
  open it. Inbox rows and account summary must immediately show read/zero
  without a full refresh; after reconnect verify the exact flag is synced,
  and a stale snapshot or changed UIDVALIDITY cannot overwrite a later choice.
  Use only synthetic fixtures or an isolated controlled SMTP/IMAP test
  endpoint; no real recipients.
- Reply to and forward a large, line-heavy synthetic message, including
  Unicode. The composer should open with a small editable reply and a read-only
  expandable quote, preserve exact outgoing text unless deliberately edited,
  and keep the long-message warning when the actual draft budget is exceeded.
  Verify the recipient and subject are not silently shortened and Back leaves
  the original open.
- With a synthetic IMAP test service, validate sparse UID ranges, messages
  removed during a check, and incomplete envelope results. A partial
  response must not mark that range as checked or silently skip unread mail.
- On a server without native MOVE, verify the normal copy/remove path and
  interrupt it after the copy. Return to the Inbox and retry after an app
  restart. Verify the destination contains no extra copy and ambiguous
  state is disclosed. Confirm behavior on servers with native MOVE too.
- In attachment editions, add multiple batches of very small files using
  the system picker, including a voice note at the boundary. Check the
  total count, skipped-file feedback, and that a saved pre-update draft
  with too many files keeps its files until the user removes them. Kosher
  should continue to accept no attachments.

## Full-review verification before release

- In Settings, set Inbox auto-refresh Off. Open and switch folders on an
  offline phone and a connected phone; no automatic foreground refresh should
  start. Manual Refresh works. On-open mode checks stale folders; its timer is
  separate from the optional new-mail notifications.
- On two test accounts, repair a login from the account editor and return to
  the existing Inbox. Switch account/folder during a slow fetch and check that
  only the current view updates. Start a cache fetch, remove that exact test
  account from a second view after clearing its unsent work, and verify the
  old responses cannot recreate private mail or attachment cache entries.
- With the keypad, move through several cached Inbox windows, open a
  conversation, change unread ordering, then return. After rotation or
  process recreation, check the last focused row and scoped selection, search
  count after clearing T9, and long subject in Reader Details. Open Contacts
  independently, deny and grant permission, and verify unrelated mail never
  requires it. Hold a learned key during capture/save; repeat and a canceled
  release must do nothing, and Back from teaching must keep the saved mode.
- With test IMAP and SMTP servers, cover missing sent folders, mixed mail/SMTP
  providers, legacy or changed SMTP routes, interrupted sends, stale Drafts
  metadata, changed mailbox generation, and failed remote cleanup. Verify an
  older Compose editor keeps its own attachment until deliberately discarded.
  A pending copy must be recoverable without sending a second message.
- Send sparse and dense mail batches with notification details disabled and
  enabled. Verify count-only reveals no account, only new arrivals trigger an
  alert, and reading/removing mail redacts the affected preview. Observe
  WorkManager with Android background restrictions; cadence is not guaranteed
  on a sleeping or restricted phone.
- In attachment editions, share text plus files into a signature-enabled
  account, rotate during import, and switch between two available senders.
  Verify skipped files are visible, private cache cleanup never removes files
  explicitly saved in Downloads, and stale Reader actions do not open over
  the newer view. For Pro/Max, a manual image approval must never
  carry over to another message; only the deliberately selected automatic
  mode can load external images without a new message-level action.
  Compare text and formatted link settings. Do this after
  the automated four-edition suite, before signing or publishing.
