#!/usr/bin/env bash
# Offline-capable, pinned FreeRDP build for the explicitly enabled Android RDP feature.
set -euo pipefail
export LC_ALL=C
export SOURCE_DATE_EPOCH=1796169600  # Fixed for OpenSSL build metadata.
unset CC CXX AR RANLIB CFLAGS CXXFLAGS CPPFLAGS LDFLAGS
root=$(cd "$(dirname "$0")/.." && pwd)
freerdp_commit=f7bb5b712d625c4213db35ec2b3d2688cf971ff7
freerdp_sha=f2fd3bab909a503c0f0e2f36eabfa03842db53e82d2aaf480855d246185f0b26
openssl_commit=938b2b47eb2a7c2d12fd0f23aa14b560249883ca
openssl_sha=d02b6e969838d102887af8f3956e2710472dae2a070b4d943f5c76d1885a5672
ndk_version=27.2.12479018
cmake_version=3.22.1
sdk=${ANDROID_SDK_ROOT:-${ANDROID_HOME:-}}
if [[ -z "$sdk" && "$(uname -s)" == Darwin ]]; then sdk="$HOME/Library/Android/sdk"; fi
ndk=${sdk:+$sdk/ndk/$ndk_version}
cmake_bin_dir=${sdk:+$sdk/cmake/$cmake_version/bin}
jobs=4
abi=
output=
usage() {
    echo "Usage: $0 --abi {armeabi-v7a|arm64-v8a|x86|x86_64|all} --output DIR [--ndk DIR] [--cmake DIR] [--jobs 1..8]" >&2
    exit 2
}
while [[ $# -gt 0 ]]; do
    [[ $# -ge 2 ]] || usage
    case "$1" in
        --abi) abi=$2 ;;
        --output) output=$2 ;;
        --ndk) ndk=$2 ;;
        --cmake) cmake_bin_dir=$2 ;;
        --jobs) jobs=$2 ;;
        *) usage ;;
    esac
    shift 2
done
[[ -n "$output" && "$jobs" =~ ^[1-8]$ ]] || usage
case "$abi" in
    all) abis=(armeabi-v7a arm64-v8a x86 x86_64) ;;
    armeabi-v7a|arm64-v8a|x86|x86_64) abis=("$abi") ;;
    *) usage ;;
esac
fail() { echo "RDP build: $*" >&2; exit 1; }
[[ -n "$ndk" && -f "$ndk/source.properties" ]] || fail "NDK $ndk_version not found"
[[ $(awk '/^Pkg.Revision/ {print $3}' "$ndk/source.properties") == "$ndk_version" ]] || fail "expected NDK $ndk_version"
[[ -n "$cmake_bin_dir" && -x "$cmake_bin_dir/cmake" && -x "$cmake_bin_dir/ninja" ]] || fail "SDK CMake $cmake_version and Ninja not found"
ndk=$(cd "$ndk" && pwd)
cmake_bin_dir=$(cd "$cmake_bin_dir" && pwd)
cmake="$cmake_bin_dir/cmake"
ninja="$cmake_bin_dir/ninja"
cmake_banner=$("$cmake" --version)
[[ "$cmake_banner" == "cmake version $cmake_version"* ]] || fail "expected CMake $cmake_version"
case "$(uname -s)" in
    Darwin) ndk_bin="$ndk/toolchains/llvm/prebuilt/darwin-x86_64/bin" ;;
    Linux) ndk_bin="$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin" ;;
    *) fail "unsupported build host" ;;
esac
[[ -x "$ndk_bin/llvm-readelf" ]] || fail "toolchain for this host not found"
[[ -f "$root/native/rdp/rdp_bridge.c" ]] || fail "native/rdp/rdp_bridge.c is missing"
export ANDROID_NDK_ROOT="$ndk"
export PATH="$ndk_bin:$PATH"

scratch=$(mktemp -d "${TMPDIR:-/tmp}/evnc-rdp.XXXXXX")
trap 'rm -rf -- "$scratch"' EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
cp -- "$root/native/rdp/rdp_bridge.c" "$root/native/rdp/runtime_home.h" "$scratch/"
shasum -a 256 "$scratch/runtime_home.h"
bridge_digest=$(shasum -a 256 "$scratch/rdp_bridge.c")
echo "RDP bridge SHA-256: ${bridge_digest%% *}"
mkdir -p "$output"
output=$(cd "$output" && pwd)
cache=${EVNC_RDP_DOWNLOAD_CACHE:-$scratch/downloads}
mkdir -p "$cache"

fetch() {
    local url=$1 name=$2 digest=$3 archive temporary actual
    archive="$cache/$name"
    if [[ ! -f "$archive" ]]; then
        temporary=$(mktemp "$cache/.download.XXXXXX")
        if ! curl --proto '=https' --proto-redir '=https' -fsSL --retry 2 --connect-timeout 15 --max-time 300 \
                --max-filesize 90000000 "$url" -o "$temporary"; then
            rm -f -- "$temporary"
            fail "cannot fetch $url (or preseed EVNC_RDP_DOWNLOAD_CACHE)"
        fi
        actual=$(shasum -a 256 "$temporary")
        if [[ "${actual%% *}" != "$digest" ]]; then
            rm -f -- "$temporary"
            fail "SHA-256 mismatch for $name"
        fi
        mv -f -- "$temporary" "$archive"
    fi
    actual=$(shasum -a 256 "$archive")
    [[ "${actual%% *}" == "$digest" ]] || fail "invalid cached SHA-256 for $name"
    printf '%s\n' "$archive"
}

freerdp_archive=$(fetch "https://codeload.github.com/FreeRDP/FreeRDP/tar.gz/$freerdp_commit" "FreeRDP-$freerdp_commit.tar.gz" "$freerdp_sha")
openssl_archive=$(fetch "https://codeload.github.com/openssl/openssl/tar.gz/$openssl_commit" "openssl-$openssl_commit.tar.gz" "$openssl_sha")
run_logged() {
    local log=$1
    shift
    if ! "$@" >"$log" 2>&1; then
        tail -n 100 "$log" >&2
        fail "build command failed: $1"
    fi
}

# A completed file is promoted in the destination filesystem so readers cannot see a partial write.
publish() {
    local temporary
    temporary=$(mktemp "$2.tmp.XXXXXX")
    cp -- "$1" "$temporary"
    chmod 644 "$temporary"
    mv -f -- "$temporary" "$2"
}

cat >"$scratch/exports.map" <<'MAP'
{
  global:
    JNI_OnLoad;
    JNI_OnUnload;
    Java_io_github_externalvnc_repo_manager_rdp_RdpNativeBridge_native*;
  local: *;
};
MAP
for target in "${abis[@]}"; do
    case "$target" in
        armeabi-v7a) openssl_target=android-arm; triple=armv7a-linux-androideabi; machine=ARM ;;
        arm64-v8a) openssl_target=android-arm64; triple=aarch64-linux-android; machine=AArch64 ;;
        x86) openssl_target=android-x86; triple=i686-linux-android; machine='Intel 80386' ;;
        x86_64) openssl_target=android-x86_64; triple=x86_64-linux-android; machine='Advanced Micro Devices X86-64' ;;
    esac
    echo "Building RDP for $target (Android API 26, parallel=$jobs)"
    # Reuse the source archives but discard each ABI's build before the next.
    mkdir "$scratch/work"
    tar -xf "$freerdp_archive" -C "$scratch/work"
    tar -xf "$openssl_archive" -C "$scratch/work"
    freerdp="$scratch/work/FreeRDP-$freerdp_commit"
    openssl="$scratch/work/openssl-$openssl_commit"
    build="$scratch/work/build"
    (
        cd "$openssl"
        run_logged "$scratch/work/ssl-configure.log" perl Configure "$openssl_target" -D__ANDROID_API__=26 \
            no-shared no-tests no-apps no-autoload-config --prefix=/nonexistent/evnc-rdp \
            --openssldir=/nonexistent/evnc-rdp "-ffile-prefix-map=$scratch/work=/evnc-rdp"
        run_logged "$scratch/work/ssl-build.log" make -j "$jobs" build_libs
    )
    run_logged "$scratch/work/freerdp-configure.log" "$cmake" -S "$freerdp" -B "$build" -G Ninja \
        -DCMAKE_MAKE_PROGRAM="$ninja" -DCMAKE_TOOLCHAIN_FILE="$ndk/build/cmake/android.toolchain.cmake" \
        -DANDROID_ABI="$target" -DANDROID_PLATFORM=android-26 -DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON \
        -DCMAKE_BUILD_TYPE=Release "-DCMAKE_C_FLAGS=-ffile-prefix-map=$scratch/work=/evnc-rdp" \
        -DCMAKE_POSITION_INDEPENDENT_CODE=ON -DBUILD_SHARED_LIBS=OFF \
        -DBUILD_TESTING=OFF -DOPENSSL_INCLUDE_DIR="$openssl/include" \
        -DOPENSSL_SSL_LIBRARY="$openssl/libssl.a" -DOPENSSL_CRYPTO_LIBRARY="$openssl/libcrypto.a" \
        -DWITH_CLIENT=OFF -DWITH_SERVER=OFF -DWITH_SERVER_INTERFACE=OFF -DWITH_CHANNELS=OFF \
        -DWITH_FFMPEG=OFF -DWITH_SWSCALE=OFF -DWITH_OPENH264=OFF -DWITH_X11=OFF -DWITH_WAYLAND=OFF \
        -DWITH_OPENSLES=OFF -DWITH_AAUDIO=OFF -DWITH_AAD=OFF -DWITH_KRB5=OFF \
        -DWITH_PKCS11=OFF -DWITH_PCSC_WINPR=OFF -DWITH_SMARTCARD_PCSC=OFF -DWITH_SMARTCARD_EMULATE=OFF \
        -DWITH_WINPR_TOOLS=OFF -DWITH_MANPAGES=OFF -DWITH_SAMPLE=OFF -DWITH_CCACHE=OFF
    run_logged "$scratch/work/freerdp-build.log" "$cmake" --build "$build" --target freerdp winpr --parallel "$jobs"
    library="$scratch/work/libevnc_rdp.so"
    # WinPR's Android JNI_OnLoad supplies the VM used by its thread-attach helper.
    # Do not exclude libwinpr3.a: --exclude-libs wins even over an explicit
    # global entry in the version script. The script still hides every other API.
    run_logged "$scratch/work/bridge-link.log" "$ndk_bin/${triple}26-clang" -std=c11 -O2 -Wall -Wextra -Werror \
        -shared -fPIC -fvisibility=hidden -Wl,--no-undefined,--no-undefined-version,-z,max-page-size=16384,-z,common-page-size=16384 \
        -Wl,--exclude-libs=libfreerdp3.a:libssl.a:libcrypto.a,--undefined=JNI_OnLoad,--undefined=JNI_OnUnload \
        "-Wl,--version-script=$scratch/exports.map,-soname,libevnc_rdp.so" \
        -isystem "$freerdp/include" -isystem "$build/include" \
        -isystem "$freerdp/winpr/include" -isystem "$build/winpr/include" \
        "$scratch/rdp_bridge.c" -Wl,--start-group "$build/libfreerdp/libfreerdp3.a" \
        "$build/winpr/libwinpr/libwinpr3.a" "$openssl/libssl.a" "$openssl/libcrypto.a" \
        -Wl,--end-group -landroid -llog -ldl -lm -latomic -o "$library"
    "$ndk_bin/llvm-strip" --strip-unneeded "$library"
    "$ndk_bin/llvm-readelf" -h "$library" | grep -F "Machine:" | grep -Fq "$machine" || fail "unexpected ELF machine for $target"
    "$ndk_bin/llvm-readelf" -Wl "$library" | awk '$1 == "LOAD" { ++n; if ($NF != "0x4000") bad=1 } END {exit (!n || bad)}' \
        || fail "non-16 KiB ELF load segment for $target"
    "$ndk_bin/llvm-nm" -D --defined-only --format=posix "$library" | awk '
        $1 == "JNI_OnLoad" && $2 == "T" {++load; next}
        $1 == "JNI_OnUnload" && $2 == "T" {++unload; next}
        $1 ~ /^Java_io_github_externalvnc_repo_manager_rdp_RdpNativeBridge_native[[:alnum:]_]+$/ && $2 == "T" {++methods; next}
        NF {bad=1; print "unexpected export: " $1 > "/dev/stderr"}
        END {exit (load != 1 || unload != 1 || methods != 13 || bad)}' || fail "invalid JNI symbol exports for $target"
    mkdir -p "$output/jniLibs/$target" "$output/assets/rdp-licenses"
    publish "$freerdp/LICENSE" "$output/assets/rdp-licenses/FreeRDP-LICENSE.txt"
    publish "$freerdp/winpr/libwinpr/sysinfo/cpufeatures/NOTICE" "$output/assets/rdp-licenses/Android-cpufeatures-NOTICE.txt"
    sed '/^ \*\//q' "$freerdp/winpr/libwinpr/sysinfo/cpufeatures/cpu-features.c" \
        > "$scratch/work/Android-cpufeatures-LICENSE.txt"
    publish "$scratch/work/Android-cpufeatures-LICENSE.txt" "$output/assets/rdp-licenses/Android-cpufeatures-LICENSE.txt"
    publish "$openssl/LICENSE.txt" "$output/assets/rdp-licenses/OpenSSL-LICENSE.txt"
    publish "$root/native/rdp/THIRD_PARTY.md" "$output/assets/rdp-licenses/THIRD_PARTY.md"
    for component in "$freerdp" "$openssl"; do
        for notice in NOTICE NOTICE.txt; do
            if [[ -f "$component/$notice" ]]; then
                publish "$component/$notice" "$output/assets/rdp-licenses/${component##*/}-$notice"
            fi
        done
    done
    publish "$library" "$output/jniLibs/$target/libevnc_rdp.so"
    shasum -a 256 "$output/jniLibs/$target/libevnc_rdp.so"
    rm -rf -- "$scratch/work"
done
