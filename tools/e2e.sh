#!/usr/bin/env bash
# Dispatch only the checked out, published commit. Do not retry a dispatch on ambiguous failure.
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."
repo=sakihado/rikkahub
workflow=build-fileapi-debug.yml
sha=$(git rev-parse HEAD)
case ${1:-} in
    room|smoke|originals|live)
        mode=$1
        args=()
        if [[ $mode == live ]]; then
            [[ ${2:-} == --approve-one-request ]] || { echo 'Use live --approve-one-request for a paid run.' >&2; exit 2; }
            args=(-f "live_sha=$sha")
        fi
        branch=$(git symbolic-ref --short HEAD)
        [[ -z $(git status --porcelain) ]] || { echo 'Commit changes before testing.' >&2; exit 2; }
        remote=$(gh api "repos/$repo/git/ref/heads/$branch" --jq '.object.sha')
        [[ $remote == "$sha" ]] || { echo 'Push this branch first.' >&2; exit 2; }
        token=$(python3 -c 'import uuid; print(uuid.uuid4().hex)')
        title="RikkaHub / $branch / E2E / $mode-$token"
        echo "Dispatch $sha / $title"
        gh workflow run "$workflow" -R "$repo" --ref "$branch" -f "mode=$mode" -f "smoke_id=$token" "${args[@]}"
        for _ in {1..20}; do
            sleep 4
            runs=$(gh run list -R "$repo" -w "$workflow" -e workflow_dispatch -b "$branch" -c "$sha" --json databaseId,displayTitle)
            id=$(jq -r --arg title "$title" '.[] | select(.displayTitle == $title) | .databaseId' <<< "$runs")
            [[ -z $id ]] || break
        done
        [[ $id =~ ^[0-9]+$ ]] || { echo 'Cannot identify run. Check Actions before dispatching again.' >&2; exit 1; }
        ;;
    collect)
        id=${2:?missing run ID}
        [[ $id =~ ^[0-9]+$ ]]
        if [[ $# == 3 ]]; then
            [[ $3 =~ ^[0-9a-f]{40}$ ]] || { echo 'Expected full commit SHA.' >&2; exit 2; }
            sha=$3
        elif [[ $# != 2 ]]; then
            exit 2
        fi
        ;;
    *) echo 'Usage: tools/e2e.sh room | smoke | originals | live --approve-one-request | collect RUN_ID [FULL_SHA]' >&2; exit 2 ;;
esac
echo "Run $id ($sha); resume: tools/e2e.sh collect $id $sha"
run() {
    gh api "repos/$repo/actions/runs/$id" | jq -e --arg sha "$sha" --arg path ".github/workflows/$workflow" '
        ("RikkaHub / " + .head_branch + " / ") as $prefix
        | select(.head_sha == $sha and .path == $path and .event == "workflow_dispatch" and
            (.display_title | startswith($prefix)))
        # Older runs did not include the E2E label.
        | (.display_title | ltrimstr($prefix) | capture("^(E2E / )?(?<mode>room|smoke|originals|live)-[a-f0-9]*$").mode) as $mode
        | {status, conclusion, mode: $mode}'
}
meta=$(run)
if [[ $(jq -r .status <<< "$meta") != completed ]]; then
    gh run watch -R "$repo" "$id" -i 20 > /dev/null
    meta=$(run)
fi
[[ $(jq -r .status <<< "$meta") == completed ]]
mode=$(jq -er .mode <<< "$meta")
mkdir -p build/e2e
out=$(mktemp -d "$PWD/build/e2e/$mode-$id-XXXXXX")
printf 'Report: %s\n' "$out"
gh run download -R "$repo" "$id" -n "chat-$mode" -D "$out" || {
    echo "Missing report. Inspect: gh run view -R $repo $id --log-failed" >&2
    exit 1
}
# Use the verifier identity from the tested commit, not the shape of a possibly
# incomplete report. Never execute code from an artifact or a different revision.
case $mode in
    smoke|originals) checker=tools/e2e/check-report.py ;;
    room) checker=tools/e2e/check-room.py ;;
    live) checker=tools/e2e/live.py ;;
esac
# A shallow checkout may not contain the commit. Ask for its blob ID, not a branch tip.
blob=$(git rev-parse --verify "$sha:$checker" 2>/dev/null) ||
    blob=$(gh api "repos/$repo/contents/$checker?ref=$sha" --jq '.sha')
format=()
if [[ $mode == originals ]]; then format=(originals); fi
case "$mode:$blob" in
    smoke:71ee8fac0877bff74949f485c6f5b87d2615a1fc) format=(users) ;;    # initial four turns
    smoke:4d3fffc160d5b96d61b16384f31b20b64837df48) format=(history) ;;  # interleaved turns
    smoke:682fb511a6b9cb0c759341697d2f57f328f653ab) format=(faults) ;;
    smoke:0d972e8b2819fa54b807d846cced7aa68ea7034c) format=(faults) ;;   # first six-request smoke
    smoke:edb3eeb3f71ee8c1efa1d5092e2b034ae1be31a3) format=(faults) ;;   # six-request smoke before originals follow-up
    originals:edb3eeb3f71ee8c1efa1d5092e2b034ae1be31a3) format=(originals_9) ;;  # nine-request originals before follow-up
    room:4a67b98818682b342fdb1095f443957967ad4da7) format=(before-storage) ;;
    room:906494f109c4688d322f9a7e5ceba1bbecad9c78) format=(before-upgrade-regressions) ;;
    room:02fce788e2a5176034fa2aa6fd2e85b4185cad2e) format=(initial-upgrade) ;;
    room:a4c245723e8b32d23fe5e0cbceb2864c51cac8dc|room:6c82d111f1a27ffda1c6a6ff48d4544c958ad9a9) format=(pre-upgrade) ;;
    *)
        if [[ $blob != "$(git hash-object "$checker")" ]]; then
            echo "Unsupported $mode report version ($blob). Use a trusted checkout matching $sha to collect $id; do not redispatch." >&2
            exit 1
        fi
        ;;
esac
if [[ $mode == room ]]; then
    python3 -I "$checker" "$out" "$sha" "${format[@]}"
    [[ $(jq -r .conclusion <<< "$meta") == success ]]
    exit 0
fi
if [[ $mode == live ]]; then
    cat "$out/result.json"
    [[ $(jq -r .conclusion <<< "$meta") == success ]]
    python3 -I "$checker" check "$out/result.json" "$sha"
    exit 0
fi
cat "$out/result.txt"
if [[ -f $out/steps.txt ]]; then cat "$out/steps.txt"; fi
if [[ -f $out/requests.jsonl ]]; then cat "$out/requests.jsonl"; fi
[[ $(jq -r .conclusion <<< "$meta") == success ]]
python3 -I "$checker" "$out" "$sha" "${format[@]}"
