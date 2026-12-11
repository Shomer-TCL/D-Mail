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
