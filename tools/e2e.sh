#!/usr/bin/env bash
# Dispatch only the checked out, published commit. Do not retry a dispatch on ambiguous failure.
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."
repo=sakihado/rikkahub
workflow=build-fileapi-debug.yml
sha=$(git rev-parse HEAD)
case ${1:-} in
    smoke)
        branch=$(git symbolic-ref --short HEAD)
        [[ -z $(git status --porcelain) ]] || { echo 'Commit changes before smoke.' >&2; exit 2; }
        remote=$(gh api "repos/$repo/git/ref/heads/$branch" --jq '.object.sha')
        [[ $remote == "$sha" ]] || { echo 'Push this branch first.' >&2; exit 2; }
        token=$(python3 -c 'import uuid; print(uuid.uuid4().hex)')
        title="RikkaHub / $branch / smoke-$token"
        echo "Dispatch $sha / $title"
        gh workflow run "$workflow" -R "$repo" --ref "$branch" -f mode=smoke -f smoke_id="$token"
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
        ;;
    *) echo 'Usage: tools/e2e.sh smoke | collect RUN_ID' >&2; exit 2 ;;
esac
echo "Run $id ($sha); resume: tools/e2e.sh collect $id"
run() {
    gh api "repos/$repo/actions/runs/$id" | jq -e --arg sha "$sha" --arg path ".github/workflows/$workflow" '
        .head_branch as $branch | select(.head_sha == $sha and .path == $path and .event == "workflow_dispatch" and
            (.display_title | startswith("RikkaHub / " + $branch + " / smoke-")))
        | {status, conclusion, run_attempt}'
}
meta=$(run)
if [[ $(jq -r .status <<< "$meta") != completed ]]; then
    gh run watch -R "$repo" "$id" -i 20 > /dev/null
    meta=$(run)
fi
[[ $(jq -r .status <<< "$meta") == completed ]]
mkdir -p build/e2e
out=$(mktemp -d "$PWD/build/e2e/smoke-$id-XXXXXX")
printf 'Report: %s\n' "$out"
gh run download -R "$repo" "$id" -n chat-smoke -D "$out" || {
    echo "Missing report. Inspect: gh run view -R $repo $id --log-failed" >&2
    exit 1
}
cat "$out/result.txt"
if [[ -f $out/steps.txt ]]; then cat "$out/steps.txt"; fi
if [[ -f $out/requests.jsonl ]]; then cat "$out/requests.jsonl"; fi
[[ $(jq -r .conclusion <<< "$meta") == success ]]
python3 tools/e2e/check-report.py "$out" "$sha"
