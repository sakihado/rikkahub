#!/usr/bin/env bash
# Disposable hosted AVD only. Never run against a developer's connected device.
set -euo pipefail
[[ ${GITHUB_ACTIONS:-} == true && ${ANDROID_SERIAL:-} == emulator-5554 ]]
[[ $(adb shell getprop ro.kernel.qemu | tr -d '\r') == 1 ]]
app=me.rerere.rikkahub.debug
out=build/smoke
mkdir -p "$out"
phase=install
suite=faults
args=()
phases=(chat restart disconnect gateway reopen)
runner="$app.test/androidx.test.runner.AndroidJUnitRunner"
if [[ ${1:-} == originals ]]; then
    suite=originals
    args=(-PoriginalHistoryTest=true)
    runner="$app.test/me.rerere.rikkahub.e2e.OriginalHistoryRunner"
    phases+=(supplement verify)
fi
collect() {
    local status=$?
    set +e
    printf 'sha=%s\nphase=%s\nstatus=%s\n' "$GITHUB_SHA" "$phase" "$status" > "$out/result.txt"
    adb logcat -d -t 250 -s ChatSmoke:I MockOpenAI:W AndroidRuntime:E > "$out/logcat.txt"
    local files
    files=$(adb shell run-as "$app" ls -1 files/smoke | tr -d '\r')
    for file in steps.txt requests.jsonl {launcher,paused,chat,restart,disconnect,gateway,reopen,supplement,verify,failure}.{png,xml}; do
        grep -Fxq "$file" <<< "$files" || continue
        if adb exec-out run-as "$app" cat "files/smoke/$file" > "$out/$file" && [[ -s $out/$file ]]; then
            continue
        fi
        rm -f "$out/$file"
    done
    if ((status != 0)); then
        adb exec-out screencap -p > "$out/screen.png"
        timeout 15 adb shell uiautomator dump /data/local/tmp/smoke.xml && adb pull /data/local/tmp/smoke.xml "$out/window.xml"
    fi
    if ((status == 0)); then
        python3 tools/e2e/check-report.py "$out" "$GITHUB_SHA" "$suite"
        status=$?
    fi
    exit "$status"
}
if [[ ${1:-} != prepare-live ]]; then trap collect EXIT; fi
# Let AGP resolve splits and injected-build output paths for the disposable device.
./gradlew :app:installGithubDebug :app:installGithubDebugAndroidTest \
    --build-cache --no-daemon --console=plain -Pandroid.injected.build.abi=x86_64 "${args[@]}"
phase=verify_install
for package in "$app" "$app.test"; do
    adb shell pm path "$package" | tee -a "$out/packages.txt" | grep '^package:'
done
adb shell pm list instrumentation "$app" | tr -d '\r' | tee "$out/runner.txt" \
    | grep -Fx "instrumentation:$runner (target=$app)"
phase=configure
adb shell pm grant "$app" android.permission.POST_NOTIFICATIONS
adb shell settings put secure show_ime_with_hard_keyboard 0
if [[ ${1:-} == prepare-live ]]; then
    mkdir -p build/live
    exit 0
fi
for phase in "${phases[@]}"; do
    if [[ $phase != chat ]]; then
        adb shell am force-stop "$app"
        [[ -z $(adb shell pidof "$app") ]]
    fi
    timeout 240 adb shell am instrument -w -r -e smokePhase "$phase" -e hostedMockAvd 1 \
        -e class me.rerere.rikkahub.e2e.ChatSmokeTest "$runner" \
        | tee "$out/$phase.txt"
    # am instrument can exit zero on a failed or skipped test.
    grep -Eq '^OK \(1 test\)' "$out/$phase.txt"
    adb exec-out run-as "$app" cat files/smoke/steps.txt | grep -Fx "passed $phase"
done
