#!/bin/bash
# Disposable GitHub runner only. No account configuration, no persistent cache and no model secrets.
set -euo pipefail
[[ $GITHUB_REPOSITORY == sakihado/rikkahub && $GITHUB_REF == refs/heads/test/context-eval ]]
[[ $GITHUB_EVENT_NAME == workflow_dispatch && $GITHUB_ACTOR == sakihado && $GITHUB_RUN_ATTEMPT == 1 ]]
[[ $GITHUB_SHA == "$APPROVED" && $(git rev-parse HEAD) == "$APPROVED" ]]
[[ $(git branch --show-current) == test/context-eval && -z $(git status --porcelain) ]]
[[ -z ${C031_KEY+x} ]]
export C031_MOCK="$RUNNER_TEMP/c031-mock"
python3 -IB tools/context-c031/channel.py prepare
export GRADLE_USER_HOME="$RUNNER_TEMP/c031-gradle"
mkdir -m700 "$GRADLE_USER_HOME"
echo "GRADLE_USER_HOME=$GRADLE_USER_HOME" >> "$GITHUB_ENV"
cat > "$GRADLE_USER_HOME/gradle.properties" <<'EOF'
org.gradle.workers.max=4
org.gradle.jvmargs=-Xmx4232m -Dfile.encoding=UTF-8
kotlin.compiler.execution.strategy=in-process
org.gradle.caching=true
EOF
# This build is trusted. Never build a returned source tree on the runner.
./gradlew --no-daemon --no-configuration-cache --console=plain :app:testGithubDebugUnitTest --rerun \
    -x :web:buildWebUi --tests '*context.eval.BlindBoundaryTest' --tests '*context.eval.GroupingTest' \
    --tests '*context.eval.BlindBatch.mock' --tests '*context.eval.TrialBoundaryTest'
python3 -IB tools/context-c031/channel.py validate
python3 -IB tools/tests/test_c031_transport.py

# Copy just the clean Gradle dependencies, build cache and required SDK. No checkout, home or runner credentials.
context=$(mktemp -d "$RUNNER_TEMP/c031-image.XXXXXX")
mkdir -p "$context/offline/caches" "$context/android/platforms" "$context/android/build-tools"
cp -a "$ANDROID_HOME/platforms/android-37.2" "$context/android/platforms/"
# :terminal configures its externalNativeBuild even for JVM-only tests. Use the exact SDK
# components installed by the trusted build; Gradle must not need an SDK download in the grader.
mkdir -p "$context/android/ndk" "$context/android/cmake"
cp -a "$ANDROID_HOME/ndk/28.2.13676358" "$context/android/ndk/"
if [[ -d $ANDROID_HOME/cmake/3.22.1 ]]; then cp -a "$ANDROID_HOME/cmake/3.22.1" "$context/android/cmake/"; fi
for sdk in "$ANDROID_HOME"/build-tools/{36,37}.*; do
    if [[ -d $sdk ]]; then cp -a "$sdk" "$context/android/build-tools/"; fi
done
cp -a "$GRADLE_USER_HOME"/{wrapper,gradle.properties} "$context/offline/"
cp -a "$GRADLE_USER_HOME"/caches/{modules-2,build-cache-1} "$context/offline/caches/"
# Use the same JVM for Gradle cache compatibility. Only its installation is copied.
cp -aL "$JAVA_HOME" "$context/jdk"
chmod -R a+rX "$context/android" "$context/jdk"
docker build --iidfile "$RUNNER_TEMP/c031-image.id" -f - "$context" <<'DOCKER'
FROM ubuntu:24.04
RUN apt-get update -qq && DEBIAN_FRONTEND=noninteractive apt-get install -yqq --no-install-recommends python3 unzip libfontconfig1 libfreetype6 libxext6 libxi6 libxrender1 libxtst6 libasound2t64 && rm -rf /var/lib/apt/lists/* && useradd --uid 10001 --user-group --home-dir /work/home worker
ENV JAVA_HOME=/opt/jdk ANDROID_HOME=/opt/android
COPY jdk /opt/jdk
COPY android /opt/android
COPY --chown=10001:10001 offline /opt/offline
DOCKER
rm -rf -- "$context"
python3 -IB tools/context-c031/channel.py controls
