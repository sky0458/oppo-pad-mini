#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
scratch=$(mktemp -d)
trap 'rm -rf -- "$scratch"' EXIT
sources=app/src/main/java/io/github/externalvnc
revision=$(git rev-parse "${1:-HEAD}^{commit}")
git archive "$revision" "$sources" | tar -x -C "$scratch"
root="$scratch/$sources"
rfb="$root/repo/manager/rfb"
parts=()
while IFS= read -r f; do parts+=("$f"); done < <(
    find "$rfb" -maxdepth 1 -name '*.java' ! -name RfbConnections.java ! -name TailnetNetwork.java
    find "$rfb/codec" "$rfb/quality" -name '*.java'
)
javac -d "$scratch/classes" "$root"/{common,repo,domain,service}/*.java "${parts[@]}" \
    scripts/benchmark/{LoopbackViewer,RfbLoopbackBenchmark,StageTiming,InputMarkerLoopback}.java
asm=java.base/jdk.internal.org.objectweb.asm=ALL-UNNAMED
javac --add-exports "$asm" -d "$scratch/agent" scripts/benchmark/InputMarkerAgent.java
printf 'Premain-Class: InputMarkerAgent\n' > "$scratch/manifest"
jar --create --file "$scratch/input-marker-agent.jar" --manifest "$scratch/manifest" -C "$scratch/agent" .
printf 'source=%s harness=current-worktree\n' "$revision"
java -Xmx256m --add-exports "$asm" -javaagent:"$scratch/input-marker-agent.jar" \
    -cp "$scratch/classes" InputMarkerLoopback 125 60 mixed
