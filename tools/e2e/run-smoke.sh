#!/usr/bin/env bash
# Disposable hosted AVD only. Never run against a developer's connected device.
set -euo pipefail
[[ ${GITHUB_ACTIONS:-} == true && ${ANDROID_SERIAL:-} == emulator-5554 ]]
[[ $(adb shell getprop ro.kernel.qemu | tr -d '\r') == 1 ]]
app=me.rerere.rikkahub.debug
out=build/smoke
mkdir -p "$out"
phase=install
collect() {
    local status=$?
    set +e
    printf 'sha=%s\nphase=%s\nstatus=%s\n' "$GITHUB_SHA" "$phase" "$status" > "$out/result.txt"
    adb logcat -d -t 250 -s ChatSmoke:I MockOpenAI:W AndroidRuntime:E > "$out/logcat.txt"
    local files
    files=$(adb shell run-as "$app" ls -1 files/smoke | tr -d '\r')
    for file in steps.txt requests.jsonl {paused,chat,restart,failure}.{png,xml}; do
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
        python3 tools/e2e/check-report.py "$out" "$GITHUB_SHA"
        status=$?
    fi
    exit "$status"
}
trap collect EXIT
./gradlew :app:assembleGithubDebug :app:assembleGithubDebugAndroidTest \
    --build-cache --no-daemon --console=plain -Pandroid.injected.build.abi=x86_64
shopt -s nullglob
apk=(app/build/outputs/apk/github/debug/*-x86_64-debug.apk)
if ((${#apk[@]} == 0)); then apk=(app/build/outputs/apk/github/debug/*-debug.apk); fi
tests=(app/build/outputs/apk/androidTest/github/debug/*.apk)
[[ ${#apk[@]} == 1 && ${#tests[@]} == 1 ]]
adb install -t "${apk[0]}"
adb install -t "${tests[0]}"
adb shell pm grant "$app" android.permission.POST_NOTIFICATIONS
adb shell settings put secure show_ime_with_hard_keyboard 0
for phase in chat restart; do
    if [[ $phase == restart ]]; then
        adb shell am force-stop "$app"
        [[ -z $(adb shell pidof "$app") ]]
    fi
    timeout 240 adb shell am instrument -w -r -e smokePhase "$phase" \
        -e class me.rerere.rikkahub.e2e.ChatSmokeTest "$app.test/androidx.test.runner.AndroidJUnitRunner" \
        | tee "$out/$phase.txt"
    # am instrument can exit zero on a failed or skipped test.
    grep -Eq '^OK \(1 test\)' "$out/$phase.txt"
    adb exec-out run-as "$app" cat files/smoke/steps.txt | grep -Fx "passed $phase"
done
