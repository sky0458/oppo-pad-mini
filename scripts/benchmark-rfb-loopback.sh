#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
baseline=06c81c4
trials=3
if (( $# >= 1 )); then baseline=$1; fi
if (( $# >= 2 )); then trials=$2; fi
scratch=$(mktemp -d)
trap 'rm -rf -- "$scratch"' EXIT
sources=app/src/main/java/io/github/externalvnc
harness=scripts/benchmark/RfbLoopbackBenchmark.java

compile() {
    local root=$1
    local classes=$2
    local rfb=$root/repo/manager/rfb
    local parts=("$rfb/RfbClient.java" "$rfb/AppleDhAuth.java")
    if [[ -f "$rfb/TcpDialer.java" ]]; then
        parts+=("$rfb/TcpDialer.java" "$rfb/FrameCoverage.java" "$rfb/SocketProgress.java"
                "$rfb/FramebufferRequestCoordinator.java" "$rfb/OutboundScheduler.java" "$rfb/TransportHealthWatchdog.java")
    fi
    if [[ -f "$rfb/FramebufferState.java" ]]; then
        parts+=("$rfb/FramebufferState.java")
    fi
    if [[ -f "$rfb/ApplePushController.java" ]]; then
        parts+=("$rfb/ApplePushController.java")
    fi
    for extra_rfb in RfbHandshake.java AppleDisplayProtocol.java RectangleDecodeDispatcher.java DamageTiles.java FramebufferDamage.java FramebufferPresentation.java FramebufferUpdateStats.java ResolutionController.java RfbResolution.java; do
        if [[ -f "$rfb/$extra_rfb" ]]; then
            parts+=("$rfb/$extra_rfb")
        fi
    done
    while IFS= read -r extra; do
        parts+=("$extra")
    done < <(find "$rfb/codec" "$rfb/quality" -name '*.java' 2>/dev/null | sort || true)
    javac -d "$classes" "$root"/common/*.java "$root"/repo/*.java "$root"/domain/*.java "$root"/service/*.java \
        "${parts[@]}" "$harness" scripts/benchmark/LoopbackViewer.java scripts/benchmark/ApplePresentationBenchmark.java
}
if [[ $baseline == --presentation || $baseline == --presentation-smoke ]]; then
    mode=$baseline
    baseline=${2:-15ac32c}
    trials=${3:-5}
    mkdir -p "$scratch/baseline"
    git archive "$baseline" "$sources" | tar -x -C "$scratch/baseline"
    compile "$scratch/baseline/$sources" "$scratch/old"
    compile "$sources" "$scratch/new"
    header='version,trial,width,height,cap,offered,ui_pause_ms,seconds,applied,active_fps,full_surface_copies,surface_copy_bytes,apply_p95_ms,final_delivery_ms,crc32,correct'
    printf '%s\n' "$header"
    if [[ $mode == --presentation-smoke ]]; then
        for cap in 5 10 20 30; do
            printf 'new,1,%s\n' "$(java -Xmx384m -cp "$scratch/new" ApplePresentationBenchmark 320 180 "$cap" 90 0)"
        done
        exit
    fi
    for ((trial = 1; trial <= trials; trial++)); do
        versions=(old new)
        if (( trial % 2 == 0 )); then versions=(new old); fi
        for geometry in '1920 1080' '2560 1440' '3840 2160' '4740 2160'; do
            read -r w h <<< "$geometry"
            for version in "${versions[@]}"; do
                for pause in 0 250; do
                    result=$(java -Xmx384m -XX:ActiveProcessorCount=2 -cp "$scratch/$version" \
                        ApplePresentationBenchmark "$w" "$h" 30 180 "$pause")
                    printf '%s,%d,%s\n' "$version" "$trial" "$result"
                done
            done
        done
    done
    exit
fi
if [[ $baseline == --soak ]]; then
    if (( $# != 4 )); then
        printf '%s\n' 'Usage: benchmark-rfb-loopback.sh --soak PROFILE SECONDS CONNECTIONS' >&2
        exit 2
    fi
    compile "$sources" "$scratch/soak"
    java -Xmx256m -cp "$scratch/soak" RfbLoopbackBenchmark 30 0 0 "$2" "$3" "$4" viewer
    exit
fi

mkdir -p "$scratch/baseline"
git archive "$baseline" "$sources" | tar -x -C "$scratch/baseline"
compile "$scratch/baseline/$sources" "$scratch/old"
compile "$sources" "$scratch/new"

printf '%s\n' 'version,trial,target,peer_delay_ms,peer_mbps,frames,incremental,full,rx_bytes,tx_bytes,keys,enqueue_to_peer_p95_ms'
for ((trial = 1; trial <= trials; trial++)); do
    for condition in '0 0' '100 5'; do
        read -r delay cap <<< "$condition"
        configuration_order=('old 60' 'new 60' 'new 10')
        if (( trial % 2 == 0 )); then configuration_order=('new 60' 'old 60' 'new 10'); fi
        for configuration in "${configuration_order[@]}"; do
            read -r version fps <<< "$configuration"
            result=$(java -cp "$scratch/$version" RfbLoopbackBenchmark "$fps" "$delay" "$cap")
            printf '%s,%d,%s\n' "$version" "$trial" "$result"
        done
    done
done
