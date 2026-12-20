#!/usr/bin/env bash
set -euo pipefail

# Cross-compiles rust_core into app/src/main/jniLibs/arm64-v8a/libforge_core.so
# Requires: rustup target add aarch64-linux-android, cargo install cargo-ndk, ANDROID_NDK_HOME

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
RUST_DIR="${PROJECT_ROOT}/rust_core"
OUT_DIR="${PROJECT_ROOT}/app/src/main/jniLibs"

if [[ -z "${ANDROID_NDK_HOME:-}" ]]; then
  echo "ERROR: ANDROID_NDK_HOME is not set." >&2
  exit 1
fi

if ! command -v cargo-ndk >/dev/null 2>&1; then
  echo "ERROR: cargo-ndk is not installed. Run: cargo install cargo-ndk" >&2
  exit 1
fi

mkdir -p "${OUT_DIR}"

echo "Building libforge_core.so for arm64-v8a (API 26+)..."
cd "${RUST_DIR}"
cargo ndk -t arm64-v8a --platform 26 -o "${OUT_DIR}" build --release

echo "Done: ${OUT_DIR}/arm64-v8a/libforge_core.so"
