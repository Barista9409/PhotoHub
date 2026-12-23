#!/usr/bin/env bash
# Builds the built-in Tailscale (tsnet) for the app: android/app/libs/tsbridge.aar (arm64 phones).
# Needs Go (the version in go.mod is fetched by GOTOOLCHAIN) and the Android NDK (ANDROID_NDK_HOME).
set -euo pipefail
cd "$(dirname "$0")"
export GOTOOLCHAIN="go$(sed -n 's/^go //p' go.mod)" GOFLAGS=-mod=mod
export PATH="$PATH:$(go env GOPATH)/bin"
command -v gomobile >/dev/null || go install golang.org/x/mobile/cmd/gomobile@v0.0.0-20261210021432-8278c22f72ca
command -v gobind >/dev/null || go install golang.org/x/mobile/cmd/gobind@v0.0.0-20261210021432-8278c22f72ca
mkdir -p ../app/libs
gomobile bind -target=android/arm64 -androidapi 29 -javapkg com.photohub.ts -trimpath -ldflags="-s -w" \
  -o ../app/libs/tsbridge.aar .
rm -f ../app/libs/tsbridge-sources.jar
ls -la ../app/libs/tsbridge.aar
