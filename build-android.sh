#!/usr/bin/env bash
set -euo pipefail

# Builds dkaraush/tinyasr for Android (arm64-v8a, plus armeabi-v7a when supported)
# and compiles the Quick Ball release APK (v1+v2+v3 signed, non-debuggable).
#
# Usage:
#   ./build-android.sh                  # build APK (downloads EN + HI models inside app on first run)
#   ./build-android.sh --bundle-models  # bundle EN + HI + VAD + tinypar into APK (100% offline)
#   ./build-android.sh --install        # also install APK to connected phone via adb

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
DEPS_DIR="${SCRIPT_DIR}/.deps"
TINYASR_DIR="${DEPS_DIR}/tinyasr"
THIRD_PARTY_DIR="${SCRIPT_DIR}/app/src/main/cpp/third_party/tinyasr"
ASSETS_MODELS_DIR="${SCRIPT_DIR}/app/src/main/assets/models"
MIN_API="24"

BUNDLE_MODELS=0
DO_INSTALL=0
for arg in "$@"; do
    case "$arg" in
        --bundle-models) BUNDLE_MODELS=1 ;;
        --install) DO_INSTALL=1 ;;
        -h|--help)
            sed -n '3,10p' "$0"
            exit 0
            ;;
        *)
            echo "Unknown option: $arg" >&2
            exit 1
            ;;
    esac
done

echo "==> Checking prerequisites"
for cmd in git rustc cargo rustup curl; do
    if ! command -v "$cmd" >/dev/null 2>&1; then
        echo "Missing required tool: $cmd" >&2
        exit 1
    fi
done

ANDROID_SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [[ -z "$ANDROID_SDK" || ! -d "$ANDROID_SDK" ]]; then
    echo "Set ANDROID_HOME (or ANDROID_SDK_ROOT) to your Android SDK directory." >&2
    exit 1
fi

NDK_DIR="${ANDROID_NDK_HOME:-}"
if [[ -z "$NDK_DIR" && -d "${ANDROID_SDK}/ndk" ]]; then
    NDK_DIR="$(find "${ANDROID_SDK}/ndk" -mindepth 1 -maxdepth 1 -type d | sort -V | tail -n 1)"
fi
if [[ -z "$NDK_DIR" || ! -d "$NDK_DIR" ]]; then
    echo "Android NDK not found under ${ANDROID_SDK}/ndk." >&2
    exit 1
fi

HOST_OS="$(uname -s | tr '[:upper:]' '[:lower:]')"
case "$HOST_OS" in
    linux) HOST_TAG="linux-x86_64" ;;
    darwin) HOST_TAG="darwin-x86_64" ;;
    *)
        echo "Unsupported host OS for automatic NDK toolchain detection: $HOST_OS" >&2
        exit 1
        ;;
esac

NDK_BIN="${NDK_DIR}/toolchains/llvm/prebuilt/${HOST_TAG}/bin"
if [[ ! -d "$NDK_BIN" && "$HOST_OS" == "darwin" ]]; then
    NDK_BIN="${NDK_DIR}/toolchains/llvm/prebuilt/darwin-arm64/bin"
fi
if [[ ! -d "$NDK_BIN" ]]; then
    echo "Could not find NDK LLVM toolchain bin dir at ${NDK_BIN}" >&2
    exit 1
fi

echo "==> Using SDK: ${ANDROID_SDK}"
echo "==> Using NDK: ${NDK_DIR}"

echo "==> Cloning / updating dkaraush/tinyasr"
mkdir -p "$DEPS_DIR"
if [[ ! -d "${TINYASR_DIR}/.git" ]]; then
    git clone --depth 1 https://github.com/dkaraush/tinyasr.git "$TINYASR_DIR"
else
    git -C "$TINYASR_DIR" pull --ff-only || true
fi

echo "==> Ensuring Rust target aarch64-linux-android"
rustup target add aarch64-linux-android

echo "==> Building libtinyasr.a for arm64-v8a (API ${MIN_API})"
export CC_aarch64_linux_android="${NDK_BIN}/aarch64-linux-android${MIN_API}-clang"
export AR_aarch64_linux_android="${NDK_BIN}/llvm-ar"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="${NDK_BIN}/aarch64-linux-android${MIN_API}-clang"
if ! (cd "$TINYASR_DIR" && cargo build --release --features c-api --target aarch64-linux-android 2>&1 | tee /tmp/cargo_arm64.log); then
    echo "::error::arm64 cargo failed: $(tail -n 15 /tmp/cargo_arm64.log | tr '\n' ' ')"
    exit 1
fi

BUILT_ABIS="arm64-v8a"
mkdir -p "${THIRD_PARTY_DIR}/lib/arm64-v8a" "${THIRD_PARTY_DIR}/include"
cp -f "${TINYASR_DIR}/target/aarch64-linux-android/release/libtinyasr.a" "${THIRD_PARTY_DIR}/lib/arm64-v8a/libtinyasr.a"
cp -f "${TINYASR_DIR}/include/tinyasr.h" "${THIRD_PARTY_DIR}/include/tinyasr.h"
if [[ -f "${TINYASR_DIR}/include/tinylid.h" ]]; then
    cp -f "${TINYASR_DIR}/include/tinylid.h" "${THIRD_PARTY_DIR}/include/tinylid.h"
fi

# Attempt 32-bit ARM build for broader device compatibility (gracefully skip if upstream fails on armv7)
echo "==> Attempting libtinyasr.a for armeabi-v7a (API ${MIN_API})"
if rustup target add armv7-linux-androideabi; then
    export CC_armv7_linux_androideabi="${NDK_BIN}/armv7a-linux-androideabi${MIN_API}-clang"
    export AR_armv7_linux_androideabi="${NDK_BIN}/llvm-ar"
    export CARGO_TARGET_ARMV7_LINUX_ANDROIDEABI_LINKER="${NDK_BIN}/armv7a-linux-androideabi${MIN_API}-clang"
    if (cd "$TINYASR_DIR" && cargo build --release --features c-api --target armv7-linux-androideabi 2>&1 | tee /tmp/cargo_armv7.log); then
        mkdir -p "${THIRD_PARTY_DIR}/lib/armeabi-v7a"
        cp -f "${TINYASR_DIR}/target/armv7-linux-androideabi/release/libtinyasr.a" "${THIRD_PARTY_DIR}/lib/armeabi-v7a/libtinyasr.a"
        BUILT_ABIS="arm64-v8a,armeabi-v7a"
        echo "::notice::Built armeabi-v7a successfully — shipping universal ARM32+ARM64 APK"
    else
        echo "::warning::armeabi-v7a skipped: $(tail -n 8 /tmp/cargo_armv7.log | tr '\n' ' ')"
    fi
fi

if [[ "$BUNDLE_MODELS" -eq 1 ]]; then
    echo "==> Downloading EN + HI + VAD + tinypar packs into app/src/main/assets/models/"
    mkdir -p "$ASSETS_MODELS_DIR"
    BASE_URL="https://huggingface.co/TelegramMessenger/TinyASR/resolve/main/models"
    for f in en-ru-uk.tzf.gz hi-mr-ur.tzf.gz silero_vad.onnx.gz tinypar.tpar.gz; do
        if [[ ! -s "${ASSETS_MODELS_DIR}/${f}" ]]; then
            echo "    Downloading ${f}..."
            curl -fL --retry 3 -o "${ASSETS_MODELS_DIR}/${f}.tmp" "${BASE_URL}/${f}"
            mv -f "${ASSETS_MODELS_DIR}/${f}.tmp" "${ASSETS_MODELS_DIR}/${f}"
        else
            echo "    Already cached: ${f}"
        fi
    done
fi

if [[ ! -f "${SCRIPT_DIR}/local.properties" ]]; then
    echo "sdk.dir=${ANDROID_SDK}" > "${SCRIPT_DIR}/local.properties"
fi

echo "==> Building Android release APK (ABIs: ${BUILT_ABIS}, v1+v2+v3 signed, non-debuggable)"
GRADLE_CMD="gradle"
if [[ -x "${SCRIPT_DIR}/gradlew" ]]; then
    GRADLE_CMD="./gradlew"
elif ! command -v gradle >/dev/null 2>&1; then
    echo "Neither ./gradlew nor global 'gradle' found." >&2
    exit 1
fi

(cd "$SCRIPT_DIR" && "$GRADLE_CMD" assembleRelease -PtinyasrAbis="${BUILT_ABIS}")

APK_PATH="${SCRIPT_DIR}/app/build/outputs/apk/release/app-release.apk"
echo "==> Done! APK: ${APK_PATH}"
echo "${BUILT_ABIS}" > "${SCRIPT_DIR}/.built_abis"

if [[ "$DO_INSTALL" -eq 1 ]]; then
    if command -v adb >/dev/null 2>&1; then
        echo "==> Installing APK via adb"
        adb install -r "$APK_PATH"
    else
        echo "adb not found; copy ${APK_PATH} to your phone to install manually." >&2
    fi
fi
