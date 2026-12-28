# D-Mail Android 11 QA

The full, read-only `android-e2e.yml` workflow runs the complete JVM/privacy
suite and builds one debug APK and one instrumentation APK **once per edition**.
All four editions build in parallel. Independent Android 11 jobs reuse these
exact APKs. Every device runs offline with synthetic fixtures; no sending mail,
release credentials, signing, or publishing is involved.

The centrally checked group inventory is in `qa-groups.py`. Setup is the
existing black-box account validation group. The remaining groups partition
all Android instrumented test methods; no test can be unassigned or selected
twice. A full run must pass the four builds/unit suites and every group for
every edition, including `reader-large` and `compose-history`. Raw Android
test results must prove the exact selected method identities, not simply report
an OK count. The `keys-main` group must retain nonempty native screen evidence
for each edition; all groups retain their logs and any screenshots they produce.

To start full QA:

```sh
gh workflow run android-e2e.yml --repo Shomer-TCL/D-Mail --ref <candidate-branch>
```

For a **test-only repair**, after the first group-based full run has completed
with a failed native group and all four original build/unit jobs succeeded,
pass that exact numeric workflow run ID:

```sh
gh workflow run android-e2e.yml --repo Shomer-TCL/D-Mail --ref <candidate-branch> -f reuse_failed_run=<full-failed-run-id>
```

The guard refuses incomplete, canceled, skipped, successful, forked, older
unsplit, partial, or retried workflow runs. The prior run must be the same
manual full workflow and its commit must be an ancestor of the current one.
Only the workflow file and standalone setup smoke are permitted differences;
any runtime, unit/instrumentation test, shared emulator shell, inventory, build
or dependency change requires a new full build and run. A changed setup smoke
cannot inherit success from an earlier setup harness; all editions' setup
groups must have failed to reuse artifacts for such a change. The one reviewed
keypad-mode fixture correction after the initial split is a narrow exception:
the previous exact source and both shell blob hashes are pinned, and all twelve
affected edition/group pairs (keys-main, keys-controls, outbox-search) must have
failed. It cannot inherit success from a changed group or permit an arbitrary
shell change. Each prior
edition's artifact is verified for exact source commit, edition and the
SHA-256 of both APKs before inheriting any prior evidence. Only failed
edition/group pairs run again, with the original APK bytes; passed groups are
not rebuilt or rerun. The separate retested aggregate requires the verification
plan and every selected failed group to pass. It does not imply a new APK.

For the reviewed second isolation repair only, use
`-f reuse_failed_run=52332506244`. The guard verifies both original full
run 52330190154 and first retest 52332506244, pins their commits and exact
shell repair blobs, confirms all eight keypad results passed and all four
outbox-search results failed, and reuses the same four original APK pairs.
Both native outbox-search classes run separately with fresh synthetic app data,
and each invocation must prove its own exact test identities. The other 40
successful edition/group results are inherited without rerunning them.

The older local entry point `tools/ci/android-e2e.sh [edition]` still runs the
whole suite using locally built APKs. A second argument selects one group.
Static host-only checks are `python3 tools/ci/test-qa-groups.py` and
`python3 tools/ci/test-maven-retry.py`.
