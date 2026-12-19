#!/usr/bin/env bash
# Pass paths and passwords through environment. Never pass them as command-line secrets.
set -euo pipefail
umask 077
if [[ $# != 2 ]]; then echo "Usage: sign-release.sh unsigned.apk output.apk" >&2; exit 2; fi
: "${ANDROID_HOME:?Set ANDROID_HOME}"
: "${ANDROID_RELEASE_KEYSTORE:?Set the PKCS12 keystore path}"
: "${ANDROID_RELEASE_ALIAS:?Set the signing alias}"
: "${ANDROID_RELEASE_STORE_PASSWORD:?Set the keystore password}"
: "${ANDROID_RELEASE_CERT_SHA256:?Set the expected certificate SHA-256 (64 hex digits)}"
bt="$ANDROID_HOME/build-tools/35.0.0"
expected=$(printf '%s' "$ANDROID_RELEASE_CERT_SHA256" | tr -d ':' | tr 'A-F' 'a-f')
if [[ ! $expected =~ ^[0-9a-f]{64}$ ]]; then echo "Invalid expected SHA-256" >&2; exit 2; fi
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
"$bt"/zipalign -P 16 -f 4 "$1" "$tmp/aligned.apk"
key_args=()
if [[ -n ${ANDROID_RELEASE_KEY_PASSWORD:-} ]]; then key_args=(--key-pass env:ANDROID_RELEASE_KEY_PASSWORD); fi
"$bt"/apksigner sign --ks "$ANDROID_RELEASE_KEYSTORE" --ks-key-alias "$ANDROID_RELEASE_ALIAS" \
  --ks-pass env:ANDROID_RELEASE_STORE_PASSWORD "${key_args[@]}" --v4-signing-enabled false \
  --out "$tmp/signed.apk" "$tmp/aligned.apk"
certs=$("$bt"/apksigner verify --print-certs "$tmp/signed.apk")
actual=$(printf '%s\n' "$certs" | sed -n 's/^Signer #1 certificate SHA-256 digest: //p')
if [[ "$actual" != "$expected" ]]; then
  echo "Signing certificate does not match the expected fingerprint; no release produced." >&2
  exit 3
fi
"$bt"/zipalign -c -P 16 4 "$tmp/signed.apk"
mv "$tmp/signed.apk" "$2"
