#!/usr/bin/env bash
set +x
set -euo pipefail
umask 077

# Permanent v0.19.0+ signing certificate. Only its public fingerprint belongs in Git.
readonly expected_sha256=b9f68f0f383440448b14e5419d60e3850caf61edb5b6b028692c8cdd1ace0078
readonly application_id=io.github.externalvnc

fail() {
    printf 'Test APK signing failed. %s\n' "$1" >&2
    exit 1
}

if [[ $# -ne 2 ]]; then
    fail "Usage: $0 INPUT_APK OUTPUT_APK"
fi
input_apk=$1
output_apk=$2
[[ -f "$input_apk" ]] || fail "APK file not found: $input_apk"
if [[ -d "$output_apk" || "$input_apk" -ef "$output_apk" ]]; then
    fail "Choose a separate file for the signed APK."
fi

keystore=${EXTERNALVNC_TEST_KEYSTORE:-}
if [[ -n "$keystore" && -n ${EXTERNALVNC_TEST_KEYSTORE_B64:-} ]]; then
    fail "Set only one of EXTERNALVNC_TEST_KEYSTORE and EXTERNALVNC_TEST_KEYSTORE_B64."
fi
if [[ -z "$keystore" && -z ${EXTERNALVNC_TEST_KEYSTORE_B64:-} ]]; then
    fail "Set EXTERNALVNC_TEST_KEYSTORE to the fixed PKCS12 keystore or configure EXTERNALVNC_TEST_KEYSTORE_B64."
fi
[[ -n ${EXTERNALVNC_TEST_KEYSTORE_PASSWORD:-} ]] || fail "Configure EXTERNALVNC_TEST_KEYSTORE_PASSWORD."
export EXTERNALVNC_TEST_KEYSTORE_PASSWORD
if [[ -n "$keystore" ]]; then
    [[ -f "$keystore" && -r "$keystore" ]] || fail "The configured keystore file is not readable."
    if [[ "$keystore" -ef "$output_apk" ]]; then
        fail "Choose an APK output path outside the keystore file."
    fi
fi

sdk_root=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}
[[ -n "$sdk_root" ]] || fail "Set ANDROID_HOME to an Android SDK with Build Tools 35.0.0."
apksigner="$sdk_root/build-tools/35.0.0/apksigner"
aapt="$sdk_root/build-tools/35.0.0/aapt"
[[ -x "$apksigner" && -x "$aapt" ]] || fail "Install Android SDK Build Tools 35.0.0."

badging=$("$aapt" dump badging "$input_apk") || fail "Could not read the input APK manifest."
package_name=$(awk -F "'" '/^package: name=/{print $2}' <<< "$badging")
[[ "$package_name" == "$application_id" ]] || fail "Expected package $application_id."

decoded_keystore=
staged_apk=
cleanup() {
    if [[ -n "$decoded_keystore" ]]; then
        rm -f -- "$decoded_keystore"
    fi
    if [[ -n "$staged_apk" ]]; then
        rm -f -- "$staged_apk"
    fi
}
trap cleanup EXIT
trap 'exit 1' HUP INT TERM

if [[ -z "$keystore" ]]; then
    decoded_keystore=$(mktemp "${TMPDIR:-/tmp}/external-vnc-keystore.XXXXXXXX")
    if ! printf '%s' "$EXTERNALVNC_TEST_KEYSTORE_B64" | base64 --decode > "$decoded_keystore"; then
        fail "EXTERNALVNC_TEST_KEYSTORE_B64 must contain a Base64-encoded keystore."
    fi
    unset EXTERNALVNC_TEST_KEYSTORE_B64
    keystore=$decoded_keystore
fi

output_dir=$(dirname -- "$output_apk")
mkdir -p -- "$output_dir"
staged_apk=$(mktemp "$output_dir/.external-vnc-test.XXXXXXXX")
"$apksigner" sign --ks "$keystore" --ks-type PKCS12 --ks-key-alias externalvnc \
    --ks-pass env:EXTERNALVNC_TEST_KEYSTORE_PASSWORD --key-pass env:EXTERNALVNC_TEST_KEYSTORE_PASSWORD \
    --v4-signing-enabled false --in "$input_apk" --out "$staged_apk" || fail "Check the fixed PKCS12 keystore and its password."
unset EXTERNALVNC_TEST_KEYSTORE_PASSWORD

# Match the complete signer list before replacing any existing output.
certificates=$("$apksigner" verify --print-certs "$staged_apk") || fail "The signed APK did not verify."
sha256=$(awk '/^Signer #[0-9]+ certificate SHA-256 digest: /{print $NF}' <<< "$certificates")
[[ "$sha256" == "$expected_sha256" ]] || fail "Expected a single signer with SHA-256 $expected_sha256."
mv -f -- "$staged_apk" "$output_apk"
printf 'Signed %s with certificate SHA-256 %s\n' "$output_apk" "$sha256"
