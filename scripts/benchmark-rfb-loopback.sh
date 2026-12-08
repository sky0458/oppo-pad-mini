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
    for extra_rfb in PointerBounds.java RfbInputWire.java RfbHandshake.java AppleDisplayProtocol.java RectangleDecodeDispatcher.java DamageTiles.java PatchPlanner.java PixelBufferPool.java PixelResourceHandoff.java ReaderFramebufferAccess.java FramebufferDamage.java FramebufferPresentation.java FramebufferCaptureLock.java CaptureRetry.java LegacyFramebufferDelivery.java FramebufferUpdateStats.java ResolutionController.java RfbResolution.java RfbResizeRequests.java RfbDisplayRequests.java TransportCloseDiagnostics.java PixelDataPlane.java JavaPixelDataPlane.java NativePixelDataPlane.java PixelBackendSelector.java FrameUpdateEvidence.java NativeFrameDelivery.java NativeFramePublication.java NativePlaneMetrics.java; do
        if [[ -f "$rfb/$extra_rfb" ]]; then
            parts+=("$rfb/$extra_rfb")
        fi
    done
    while IFS= read -r extra; do
        parts+=("$extra")
    done < <(find "$rfb/codec" "$rfb/quality" -name '*.java' 2>/dev/null | sort || true)
    if [[ ${3:-wire} == wire ]]; then
        javac -d "$classes" "$root"/common/*.java "$root/repo/RemoteConnection.java" "${parts[@]}" "$harness"
    else
        javac -d "$classes" "$root"/common/*.java "$root"/repo/*.java "$root"/domain/*.java "$root"/service/*.java \
            "${parts[@]}" "$harness" scripts/benchmark/LoopbackViewer.java scripts/benchmark/ApplePresentationBenchmark.java \
            scripts/benchmark/StageTiming.java "${@:4}"
    fi
}
if [[ $baseline == --presentation || $baseline == --presentation-smoke ]]; then
    mode=$baseline
    baseline=${2:-15ac32c}
    trials=${3:-5}
    compile "$sources" "$scratch/new" viewer
    header='version,trial,width,height,cap,offered,ui_pause_ms,seconds,applied,active_fps,full_surface_copies,surface_copy_bytes,apply_p95_ms,final_delivery_ms,crc32,correct'
    printf '%s\n' "$header"
    if [[ $mode == --presentation-smoke ]]; then
        for cap in 5 10 20 30; do
            result=$(java -Xmx384m -cp "$scratch/new" ApplePresentationBenchmark 320 180 "$cap" 90 0)
            printf 'new,1,%s\n' "$result"
            awk -F, -v cap="$cap" '$7 < 2 || $8 > cap + .2 || $14 != "PASS" { exit 1 }' <<< "$result"
        done
        exit
    fi
    mkdir -p "$scratch/baseline"
    git archive "$baseline" "$sources" | tar -x -C "$scratch/baseline"
    compile "$scratch/baseline/$sources" "$scratch/old" viewer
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
    git diff --quiet HEAD -- "$sources" scripts/benchmark scripts/benchmark-rfb-loopback.sh
    printf 'revision=%s sourceTree=%s utcStart=%s\n' "$(git rev-parse HEAD)" "$(git rev-parse "HEAD:$sources")" "$(date -u +%FT%TZ)"
    compile "$sources" "$scratch/soak" viewer
    java -Xmx256m -Dexternalvnc.benchmark.pixelStats="${EXTERNALVNC_SOAK_PIXEL_STATS:-false}" \
        -cp "$scratch/soak" LoopbackViewer 30 0 0 "$2" "$3" "$4"
    exit
fi

if [[ $baseline == --presentation-sample ]]; then
    if (( $# != 6 )); then
        printf '%s\n' 'Usage: benchmark-rfb-loopback.sh --presentation-sample WIDTH HEIGHT CAP UPDATES TRIALS' >&2
        exit 2
    fi
    compile "$sources" "$scratch/sample" viewer
    printf '%s\n' 'trial,width,height,cap,offered,ui_pause_ms,seconds,applied,active_fps,full_surface_copies,surface_copy_bytes,apply_p95_ms,final_delivery_ms,crc32,correct'
    for ((trial = 1; trial <= $6; trial++)); do
        row=$(java -Xmx384m -XX:ActiveProcessorCount=2 -cp "$scratch/sample" ApplePresentationBenchmark "$2" "$3" "$4" "$5" 0)
        printf '%d,%s\n' "$trial" "$row"
    done
    exit
fi
timing_agent=()
if [[ ${EXTERNALVNC_MVS_STAGE_TIMING:-false} == true || $baseline == --input-compare ]]; then
    asm_export=java.base/jdk.internal.org.objectweb.asm=ALL-UNNAMED
    mkdir -p "$scratch/agent"
    javac --add-exports "$asm_export" -d "$scratch/agent" scripts/benchmark/StageTiming{,Agent}.java
    printf '%s\n' 'Premain-Class: StageTimingAgent' > "$scratch/agent.mf"
    jar --create --file "$scratch/agent.jar" --manifest "$scratch/agent.mf" -C "$scratch/agent" .
    timing_agent=(--add-exports "$asm_export" "-javaagent:$scratch/agent.jar" -Dexternalvnc.benchmark.stageTiming=true)
fi

if [[ $baseline == --input-compare ]]; then
    if (( $# < 2 || $# > 3 )); then
        printf '%s\n' 'Usage: benchmark-rfb-loopback.sh --input-compare BASELINE [smoke]' >&2
        exit 2
    fi
    declare -A revisions=( [old]="$(git rev-parse "$2^{commit}")" [new]="$(git rev-parse HEAD)" )
    for version in old new; do
        mkdir -p "$scratch/$version"
        git archive "${revisions[$version]}" "$sources" | tar -x -C "$scratch/$version"
        compile "$scratch/$version/$sources" "$scratch/$version/classes" viewer scripts/benchmark/InteractionLoopbackBenchmark.java
    done
    printf '%s\n' 'version,sha,scenario,offered_hz,requested_fps,cap,motion_samples,pointer_or_release_packets,wheel_presses,key_packets,tagged_draws,capture_to_peer_p95_ms,peer_to_flush_handoff_p95_ms,capture_to_simulated_draw_p95_ms'
    matrix=()
    for hz in 125 500 1000; do
        for fps in 5 15 30 60 90; do matrix+=("$hz $fps mixed"); done
    done
    matrix+=('500 60 ui-stall' '1000 60 large-reader')
    if [[ ${3:-} == smoke ]]; then matrix=('125 60 mixed'); fi
    for condition in "${matrix[@]}"; do
        read -r hz fps scenario <<< "$condition"
        order=(old new)
        if (( fps % 20 == 0 )); then order=(new old); fi
        for version in "${order[@]}"; do
            printf 'version=%s sha=%s scenario=%s hz=%s fps=%s\n' "$version" "${revisions[$version]}" "$scenario" "$hz" "$fps" >&2
            row=$(java -Xmx256m -XX:ActiveProcessorCount=2 "${timing_agent[@]}" -cp "$scratch/$version/classes" \
                InteractionLoopbackBenchmark "$hz" "$fps" "$scenario")
            printf '%s,%s,%s\n' "$version" "${revisions[$version]}" "$row"
        done
    done
    exit
fi

mvs_java() {
    local classes=$1
    shift
    java -Xmx"${EXTERNALVNC_MVS_HEAP_MIB:-384}m" -XX:ActiveProcessorCount=2 \
        -Dexternalvnc.benchmark.pixelStats=true -Dexternalvnc.benchmark.adaptive="${EXTERNALVNC_MVS_ADAPTIVE:-false}" \
        -Dexternalvnc.benchmark.pauseOutput="${EXTERNALVNC_MVS_PAUSE_OUTPUT:-false}" \
        "${profiling[@]}" "${timing_agent[@]}" -cp "$classes" MvsPipelineBenchmark "$@"
}

mvs_header='scene,width,height,cap,offered_fps,offered,seconds,applied,active_fps,full_surface_copies,surface_copy_bytes,apply_p95_ms,final_delivery_ms,array_allocations,allocated_bytes,protocol_updates,written_pixels,copy_bytes,wire_bytes,control_window_ns,plan_p95_ms,capture_wait_p95_ms,capture_held_p95_ms,reader_held_p95_ms,decode_p95_ms,decode_p99_ms,decode_to_draw_p95_ms,gc_collections,crc32,correct,final_decode_to_apply_ms'

if [[ $baseline == --mvs-presentation ]]; then
    if (( $# != 8 )); then
        printf '%s\n' 'Usage: benchmark-rfb-loopback.sh --mvs-presentation WIDTH HEIGHT CAP UPDATES OFFERED_FPS SCENE TRIALS' >&2
        exit 2
    fi
    compile "$sources" "$scratch/mvs" viewer scripts/benchmark/{MvsBenchmark,MvsPipelineBenchmark}.java
    printf 'trial,%s\n' "$mvs_header"
    for ((trial = 1; trial <= $8; trial++)); do
        profiling=()
        if [[ -n ${EXTERNALVNC_MVS_JFR_DIR:-} ]]; then
            mkdir -p -- "$EXTERNALVNC_MVS_JFR_DIR"
            profiling+=("-XX:StartFlightRecording=filename=$EXTERNALVNC_MVS_JFR_DIR/mvs-$trial.jfr,settings=profile,dumponexit=true"
                        -Xlog:jfr+startup=off)
        fi
        row=$(mvs_java "$scratch/mvs" "$2" "$3" "$4" "$5" "$6" "$7")
        printf '%d,%s\n' "$trial" "$row"
    done
    exit
fi

if [[ $baseline == --mvs-compare ]]; then
    if (( $# != 10 )); then
        printf '%s\n' 'Usage: benchmark-rfb-loopback.sh --mvs-compare BASELINE CHECKPOINT WIDTH HEIGHT CAP UPDATES OFFERED_FPS SCENE TRIALS' >&2
        exit 2
    fi
    git diff --quiet HEAD -- "$sources"
    declare -A revisions=( [A]="$(git rev-parse "$2^{commit}")" [B]="$(git rev-parse "$3^{commit}")" [C]="$(git rev-parse HEAD)" )
    for version in A B C; do
        mkdir -p -- "$scratch/$version"
        git archive "${revisions[$version]}" "$sources" | tar -x -C "$scratch/$version"
        compile "$scratch/$version/$sources" "$scratch/$version/classes" viewer \
            scripts/benchmark/{MvsBenchmark,MvsPipelineBenchmark}.java
    done
    profiling=()
    printf 'version,revision,trial,%s\n' "$mvs_header"
    orders=('A B C' 'B C A' 'C A B')
    for ((trial = 1; trial <= ${10}; trial++)); do
        read -r -a order <<< "${orders[$(((trial - 1) % 3))]}"
        for version in "${order[@]}"; do
            printf 'version=%s sha=%s trial=%s\n' "$version" "${revisions[$version]}" "$trial" >&2
            row=$(mvs_java "$scratch/$version/classes" "$4" "$5" "$6" "$7" "$8" "$9")
            printf '%s,%s,%d,%s\n' "$version" "${revisions[$version]}" "$trial" "$row"
        done
    done
    exit
fi

if [[ $baseline == --mvs-de ]]; then
    if (( $# != 9 )); then
        printf '%s\n' 'Usage: benchmark-rfb-loopback.sh --mvs-de BASELINE WIDTH HEIGHT CAP UPDATES OFFERED_FPS SCENE TRIALS' >&2
        exit 2
    fi
    git diff --quiet HEAD -- "$sources"
    declare -A revisions=( [D]="$(git rev-parse "$2^{commit}")" [E]="$(git rev-parse HEAD)" )
    for version in D E; do
        mkdir -p -- "$scratch/$version"
        git archive "${revisions[$version]}" "$sources" | tar -x -C "$scratch/$version"
        compile "$scratch/$version/$sources" "$scratch/$version/classes" viewer \
            scripts/benchmark/{MvsBenchmark,MvsPipelineBenchmark}.java
    done
    profiling=()
    printf 'version,revision,trial,%s\n' "$mvs_header"
    for ((trial = 1; trial <= $9; trial++)); do
        order=(D E)
        if (( trial % 2 == 0 )); then order=(E D); fi
        for version in "${order[@]}"; do
            printf 'version=%s sha=%s trial=%s\n' "$version" "${revisions[$version]}" "$trial" >&2
            row=$(mvs_java "$scratch/$version/classes" "$3" "$4" "$5" "$6" "$7" "$8")
            printf '%s,%s,%d,%s\n' "$version" "${revisions[$version]}" "$trial" "$row"
        done
    done
    exit
fi

if [[ $baseline == --paced-smoke ]]; then
    compile "$sources" "$scratch/paced" viewer scripts/benchmark/PacedPresentationBenchmark.java
    java -Xmx256m -cp "$scratch/paced" PacedPresentationBenchmark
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
