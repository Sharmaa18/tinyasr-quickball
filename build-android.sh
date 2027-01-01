#!/usr/bin/env bash
set -euo pipefail

# Builds dkaraush/tinyasr for Android (arm64-v8a + armeabi-v7a) and compiles the universal Quick Ball APK.
#
# Usage:
#   ./build-android.sh                  # build universal APK (downloads EN + HI models inside app on first run)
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
            sed -n '3,9p' "$0"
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
    echo "Install it via Android Studio SDK Manager or:" >&2
    echo "  sdkmanager \"ndk;27.2.12479018\" \"cmake;3.22.1\" \"platforms;android-35\" \"build-tools;35.0.0\"" >&2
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

echo "==> Ensuring Rust Android targets (arm64-v8a + armeabi-v7a)"
rustup target add aarch64-linux-android armv7-linux-androideabi

echo "==> Building libtinyasr.a for arm64-v8a (API ${MIN_API})"
export CC_aarch64_linux_android="${NDK_BIN}/aarch64-linux-android${MIN_API}-clang"
export AR_aarch64_linux_android="${NDK_BIN}/llvm-ar"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="${NDK_BIN}/aarch64-linux-android${MIN_API}-clang"
(
    cd "$TINYASR_DIR"
    cargo build --release --features c-api --target aarch64-linux-android
)

echo "==> Building libtinyasr.a for armeabi-v7a (API ${MIN_API})"
export CC_armv7_linux_androideabi="${NDK_BIN}/armv7a-linux-androideabi${MIN_API}-clang"
export AR_armv7_linux_androideabi="${NDK_BIN}/llvm-ar"
export CARGO_TARGET_ARMV7_LINUX_ANDROIDEABI_LINKER="${NDK_BIN}/armv7a-linux-androideabi${MIN_API}-clang"
(
    cd "$TINYASR_DIR"
    cargo build --release --features c-api --target armv7-linux-androideabi
)

echo "==> Staging libtinyasr.a (arm64-v8a + armeabi-v7a) and headers"
mkdir -p "${THIRD_PARTY_DIR}/lib/arm64-v8a" "${THIRD_PARTY_DIR}/lib/armeabi-v7a" "${THIRD_PARTY_DIR}/include"
cp -f "${TINYASR_DIR}/target/aarch64-linux-android/release/libtinyasr.a" "${THIRD_PARTY_DIR}/lib/arm64-v8a/libtinyasr.a"
cp -f "${TINYASR_DIR}/target/armv7-linux-androideabi/release/libtinyasr.a" "${THIRD_PARTY_DIR}/lib/armeabi-v7a/libtinyasr.a"
cp -f "${TINYASR_DIR}/include/tinyasr.h" "${THIRD_PARTY_DIR}/include/tinyasr.h"
if [[ -f "${TINYASR_DIR}/include/tinylid.h" ]]; then
    cp -f "${TINYASR_DIR}/include/tinylid.h" "${THIRD_PARTY_DIR}/include/tinylid.h"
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

echo "==> Building universal Android release APK (v1+v2+v3 signed, non-debuggable)"
if [[ -x "${SCRIPT_DIR}/gradlew" ]]; then
    (cd "$SCRIPT_DIR" && ./gradlew assembleRelease)
elif command -v gradle >/dev/null 2>&1; then
    (cd "$SCRIPT_DIR" && gradle assembleRelease)
else
    echo "Neither ./gradlew nor global 'gradle' found. Open ${SCRIPT_DIR} in Android Studio and click Build." >&2
    exit 1
fi

APK_PATH="${SCRIPT_DIR}/app/build/outputs/apk/release/app-release.apk"
echo "==> Done! APK: ${APK_PATH}"

if [[ -x "${ANDROID_SDK}/build-tools/35.0.0/apksigner" ]]; then
    "${ANDROID_SDK}/build-tools/35.0.0/apksigner" verify --verbose "$APK_PATH" || true
fi

if [[ "$DO_INSTALL" -eq 1 ]]; then
    if command -v adb >/dev/null 2>&1; then
        echo "==> Installing APK via adb"
        adb install -r "$APK_PATH"
    else
        echo "adb not found; copy ${APK_PATH} to your phone to install manually." >&2
    fi
fi
