#!/usr/bin/env bash
set -euo pipefail
trap 'echo "android-e2e.sh: line $LINENO failed: $BASH_COMMAND" >&2' ERR

# Run exactly one edition for matrix CI, or all four with no argument as before.
flavors=(kosher plus pro gefilte)
if (( $# > 1 )); then
  echo "Usage: $0 [kosher|plus|pro|gefilte]" >&2
  exit 2
fi
if (( $# == 1 )); then
  case "$1" in
    kosher|plus|pro|gefilte) flavors=("$1") ;;
    *) echo "Unknown D-Mail edition: $1" >&2; exit 2 ;;
  esac
fi

if [[ ${DMAIL_MAX_DEBUG_TRIAL:-0} == 1 ]]; then
  [[ $# == 1 && ${1:-} == gefilte ]] || { echo "Trial mode requires exactly gefilte" >&2; exit 2; }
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
for flavor in "${flavors[@]}"; do
  apks=(app/build/outputs/apk/"$flavor"/debug/*.apk)
  (( ${#apks[@]} == 1 ))
  case "$flavor" in
    kosher) package=com.shomer.email ;;
    *) package="com.shomer.email.$flavor" ;;
  esac
  if [[ ${DMAIL_MAX_DEBUG_TRIAL:-0} == 1 ]]; then package=com.shomer.email.gefilte.debug; fi
  adb install "${apks[0]}"
  python3 tools/ci/android_smoke.py "$package"

  # Real soft-key presses on a screen of the phone's size, with a picture of each screen.
  tests=(app/build/outputs/apk/androidTest/"$flavor"/debug/*.apk)
  (( ${#tests[@]} == 1 ))
  adb install "${tests[0]}"
  adb shell wm size 240x320
  instrument_status=0
  result=$(timeout "$(if [[ ${DMAIL_MAX_DEBUG_TRIAL:-0} == 1 ]]; then echo 720s; else echo 480s; fi)" adb shell am instrument -w "$package.test/androidx.test.runner.AndroidJUnitRunner") || instrument_status=$?
  printf '%s\n' "$result"
  (( instrument_status == 0 )) || failed+=" $flavor"
  mkdir -p "shots/$flavor"
  if [[ ${DMAIL_MAX_STORE_TRIAL:-0} == 1 ]]; then
    # This opt-in trial is intentionally non-debuggable. Android correctly
    # denies run-as; do not bypass its app sandbox, even on the CI emulator.
    # Keep the actual screen and full instrumentation result instead.
    [[ ${DMAIL_MAX_DEBUG_TRIAL:-0} == 1 && "$package" == com.shomer.email.gefilte.debug ]]
    adb exec-out screencap -p > "shots/$flavor/store-trial-final.png"
    echo "Store trial: captured final emulator screen without run-as"
  elif ! adb exec-out run-as "$package" tar -cf - -C files shots | tar -xf - --strip-components=1 -C "shots/$flavor"; then
    echo "Could not retrieve the $flavor device evidence" >&2
    failed+=" $flavor"
  fi
  pictures=("shots/$flavor/"*.png)
  if (( ${#pictures[@]} == 0 )); then
    echo "No $flavor device screenshots were produced" >&2
    failed+=" $flavor"
  fi
  for picture in "${pictures[@]}"; do
    [[ -s "$picture" ]] || failed+=" $flavor"
  done
  adb shell wm size reset
  grep -q '^OK (' <<<"$result" || failed+=" $flavor"
  adb shell am force-stop "$package"
done
if [[ -n $failed ]]; then echo "Device checks failed in:$failed" >&2; exit 1; fi
