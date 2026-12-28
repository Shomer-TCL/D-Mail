#!/usr/bin/env bash
set -euo pipefail
trap 'echo "android-e2e.sh: line $LINENO failed: $BASH_COMMAND" >&2' ERR

# CI runs one edition and one independent group with verified shared APKs.
# Local use with one/no arguments still runs the entire previous suite.
flavors=(kosher plus pro gefilte)
group=all
if (( $# > 2 )); then
  echo "Usage: $0 [kosher|plus|pro|gefilte [group]]" >&2
  exit 2
fi
if (( $# >= 1 )); then
  case "$1" in
    kosher|plus|pro|gefilte) flavors=("$1") ;;
    *) echo "Unknown D-Mail edition: $1" >&2; exit 2 ;;
  esac
fi
if (( $# == 2 )); then group=$2; fi
selection=
if [[ "$group" != all ]]; then
  selection=$(python3 tools/ci/qa-groups.py select "$group" | jq -er '.selector')
fi
if [[ -n "${DMAIL_APK_DIR:-}" ]]; then
  (( ${#flavors[@]} == 1 ))
  python3 tools/ci/qa-groups.py verify "${flavors[0]}" "${APK_COMMIT:?}" "$DMAIL_APK_DIR"
fi

# Use a fresh, non-Google AOSP device. Do not point this check at a physical phone.
image='system-images;android-30;default;x86_64'
sdkmanager 'emulator' "$image"
echo no | avdmanager create avd --name shomer-e2e --package "$image" --device pixel_2 --force
# The flip phone has no on-screen navigation bar.
avd_config="${ANDROID_AVD_HOME:-$HOME/.android/avd}/shomer-e2e.avd/config.ini"
sed -i '/^hw.mainKeys/d' "$avd_config"
echo 'hw.mainKeys=yes' >> "$avd_config"
# Runner disks vary (4-7 GB free) and the emulator needs about 7.4 GB for its default
# data partition; drop preinstalled toolchains this job never uses.
sudo rm -rf /usr/share/dotnet /opt/ghc /usr/local/.ghcup /usr/local/share/boost "$AGENT_TOOLSDIRECTORY/CodeQL"; df -h /
test -c /dev/kvm
sudo chgrp "$(id -gn)" /dev/kvm
sudo chmod g+rw /dev/kvm

export ANDROID_SERIAL=emulator-5554
emulator -avd shomer-e2e -port 5554 -accel on -no-window -no-audio -no-boot-anim \
  -gpu swiftshader_indirect -memory 2048 -no-snapshot -wipe-data >"$RUNNER_TEMP/emulator.log" 2>&1 &
emulator_pid=$!
diagnostics() {
  status=$?
  trap - EXIT
  if [[ $status != 0 ]]; then
    tail -n 100 "$RUNNER_TEMP/emulator.log" >&2 || true
    timeout 10s adb logcat -d -t 200 AndroidRuntime:E '*:S' >&2 || true
  fi
  kill "$emulator_pid" 2>/dev/null || true
  exit "$status"
}
trap diagnostics EXIT

timeout 180s adb wait-for-device
for ((try=0; try<120; try++)); do
  if [[ $(adb shell getprop sys.boot_completed | tr -d '\r') == 1 ]]; then
    break
  fi
  sleep 2
done
[[ $(adb shell getprop sys.boot_completed | tr -d '\r') == 1 ]]
[[ $(adb shell getprop ro.build.version.sdk | tr -d '\r') == 30 ]]
adb shell input keyevent KEYCODE_WAKEUP
adb shell wm dismiss-keyguard
for setting in window_animation_scale transition_animation_scale animator_duration_scale; do
  adb shell settings put global "$setting" 0
done

adb shell svc data disable
adb shell svc wifi disable
adb shell wm density 160

shopt -s nullglob
failed=
# The old black-box setup disabled soft keyboards before the instrumentation.
# Native groups now run on independent fresh devices, so preserve that fixture
# without making every group repeat the setup smoke or depend on another APK.
adb shell settings put secure show_ime_with_hard_keyboard 0
for ime in $(adb shell ime list -s | tr -d '\r'); do
  adb shell ime disable "$ime"
done

for flavor in "${flavors[@]}"; do
  if [[ -n "${DMAIL_APK_DIR:-}" ]]; then
    apks=("$DMAIL_APK_DIR/app.apk")
    tests=("$DMAIL_APK_DIR/test.apk")
  else
    apks=(app/build/outputs/apk/"$flavor"/debug/*.apk)
    tests=(app/build/outputs/apk/androidTest/"$flavor"/debug/*.apk)
  fi
  (( ${#apks[@]} == 1 && ${#tests[@]} == 1 ))
  case "$flavor" in
    kosher) package=com.shomer.email ;;
    *) package="com.shomer.email.$flavor" ;;
  esac
  evidence="shots/$flavor/$group"
  mkdir -p "$evidence"
  adb install "${apks[0]}"

  # Keep the original external, fresh-account setup test as a mandatory
  # group for every edition, and the full local-run mode.
  if [[ "$group" == setup || "$group" == all ]]; then
    python3 tools/ci/android_smoke.py "$package" | tee "$evidence/setup.txt"
    if [[ "$group" == setup ]]; then
      adb shell am force-stop "$package"
      continue
    fi
  fi

  adb install "${tests[0]}"
  adb shell wm size 240x320
  # The original unsplit suite exercised D-pad navigation before these tests.
  # A fresh emulator may still be in touch mode: its first arrow would only
  # enter keypad mode, and a normal focusable (not touch-focusable) row won't
  # accept requestFocus(). Establish keypad mode on the launcher, without
  # opening or modifying the synthetic mail fixture or replacing any test key.
  case "$group" in
    keys-main|keys-controls|outbox-search)
      adb shell input keyevent KEYCODE_HOME
      adb shell input keyevent KEYCODE_DPAD_DOWN
      adb shell input keyevent KEYCODE_DPAD_UP
      ;;
  esac
  runner_args=()
  if [[ "$group" != all ]]; then
    [[ -n "$selection" ]]
    runner_args=(-e class "$selection")
  fi
  if [[ "$group" == outbox-search ]]; then
    # These two independently seeded tests previously shared a process.
    # Outbox's asynchronous account-removal observers can overlap Search's
    # fresh account setup. Keep both exact tests and isolate the synthetic
    # application state before Search, on this disposable offline emulator.
    IFS=, read -r -a isolated_classes <<< "$selection"
    (( ${#isolated_classes[@]} == 2 ))
    for index in "${!isolated_classes[@]}"; do
      class=${isolated_classes[index]}
      if (( index > 0 )); then
        [[ $(adb shell pm clear "$package" | tr -d '\r') == Success ]]
        adb shell input keyevent KEYCODE_HOME
        adb shell input keyevent KEYCODE_DPAD_DOWN
        adb shell input keyevent KEYCODE_DPAD_UP
      fi
      log="$evidence/instrumentation-${class##*.}.txt"
      instrument_status=0
      timeout 720s adb shell am instrument -w -r -e class "$class" \
        "$package.test/androidx.test.runner.AndroidJUnitRunner" > "$log" 2>&1 || instrument_status=$?
      cat "$log"
      if (( instrument_status != 0 )) || ! python3 tools/ci/qa-groups.py verify-result "$group" "$log" --class "$class"; then
        failed+=" $flavor/$group/${class##*.}"
      fi
      # Preserve evidence even when the next isolated test clears app data.
      if adb shell run-as "$package" test -d files/shots; then
        mkdir -p "$evidence/${class##*.}"
        adb exec-out run-as "$package" tar -cf - -C files shots | tar -xf - --strip-components=1 -C "$evidence/${class##*.}"
      fi
      adb shell am force-stop "$package"
    done
  else
    instrument_status=0
    # Raw status bundles allow the guard to prove that every selected test
    # actually ran, not just accept a runner's successful zero-test result.
    timeout 720s adb shell am instrument -w -r "${runner_args[@]}" \
      "$package.test/androidx.test.runner.AndroidJUnitRunner" > "$evidence/instrumentation.txt" 2>&1 || instrument_status=$?
    cat "$evidence/instrumentation.txt"
    if (( instrument_status != 0 )) || ! python3 tools/ci/qa-groups.py verify-result "$group" "$evidence/instrumentation.txt"; then
      failed+=" $flavor/$group"
    fi
  fi

  # Some independent classes emit no images by design; keep all images and
  # logs that they actually produce. keys-main is mandatory for every edition
  # and produces the original screen-by-screen proof, so each edition still
  # must provide nonempty screenshots, as in the previous aggregate check.
  if adb shell run-as "$package" test -d files/shots; then
    if ! adb exec-out run-as "$package" tar -cf - -C files shots | tar -xf - --strip-components=1 -C "$evidence"; then
      echo "Could not retrieve the $flavor/$group device evidence" >&2
      failed+=" $flavor/$group"
    fi
  fi
  pictures=("$evidence/"*.png)
  if [[ "$group" == keys-main || "$group" == all ]] && (( ${#pictures[@]} == 0 )); then
    echo "No $flavor/$group required device screenshots were produced" >&2
    failed+=" $flavor/$group"
  fi
  for picture in "${pictures[@]}"; do
    [[ -s "$picture" ]] || failed+=" $flavor/$group"
  done
  adb shell wm size reset
  adb shell am force-stop "$package"
done
if [[ -n $failed ]]; then echo "Device checks failed in:$failed" >&2; exit 1; fi
