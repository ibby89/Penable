#!/bin/bash
# Builds the signed release APK. The key is outside the project; its password is in the macOS Keychain.
set -eu
cd "$(dirname "$0")/.."
export JAVA_HOME=${JAVA_HOME:-$(/usr/libexec/java_home -v 21)}
export PENABLE_KEY_FILE=${PENABLE_KEY_FILE:-$HOME/.penable-signing/penable-release.p12}
PENABLE_KEY_PASSWORD=$(security find-generic-password -s penable-release-key -w)
export PENABLE_KEY_PASSWORD
./gradlew -q :app:testDebugUnitTest :app:assembleRelease
APK=app/build/outputs/apk/release/app-release.apk
"$(ls -d "$HOME"/Library/Android/sdk/build-tools/* | tail -1)/apksigner" verify --print-certs "$APK" | grep -E "SHA-256|Verified"
shasum -a 256 "$APK"
