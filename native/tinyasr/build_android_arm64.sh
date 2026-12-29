#!/usr/bin/env bash
set -euo pipefail

# Builds 16 KB page-aligned libtinyasr-jni.so (arm64-v8a) from upstream dkaraush/tinyasr
# and copies it into app/src/main/jniLibs/arm64-v8a/libtinyasr-jni.so.
#
# Does NOT touch sherpa-onnx-static-link-onnxruntime-2.0.4.aar or any sherpa-onnx .so files.

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/../.." && pwd)"
TINYASR_SRC="${TINYASR_SRC:-${SCRIPT_DIR}/third_party/tinyasr}"
BUILD_DIR="${SCRIPT_DIR}/build-arm64-v8a"
OUTPUT_SO_DIR="${REPO_ROOT}/app/src/main/jniLibs/arm64-v8a"
ANDROID_API="${ANDROID_API:-26}"

# Optional: pass RUST_TARGET_CPU_FEATURES="+neon,+dotprod" to target newer ARMv8.2+ devices.
# Default keeps baseline arm64-v8a NEON compatibility for all Android 8+ devices.
EXTRA_RUSTFLAGS="${RUSTFLAGS:-}"

for cmd in git rustup cargo cmake readelf; do
    if ! command -v "${cmd}" >/dev/null 2>&1; then
        echo "ERROR: Required tool '${cmd}' is not installed." >&2
        exit 1
    fi
done

NDK_HOME="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}"
if [[ -z "${NDK_HOME}" && -n "${ANDROID_SDK_ROOT:-}" && -d "${ANDROID_SDK_ROOT}/ndk" ]]; then
    NDK_HOME="$(find "${ANDROID_SDK_ROOT}/ndk" -maxdepth 1 -mindepth 1 -type d | sort -V | tail -n 1)"
fi
if [[ -z "${NDK_HOME}" || ! -d "${NDK_HOME}" ]]; then
    echo "ERROR: Android NDK not found. Set ANDROID_NDK_HOME." >&2
    exit 1
fi

HOST_TAG=""
case "$(uname -s)-$(uname -m)" in
    Linux-x86_64) HOST_TAG="linux-x86_64" ;;
    Darwin-arm64) HOST_TAG="darwin-arm64" ;;
    Darwin-x86_64) HOST_TAG="darwin-x86_64" ;;
    *)
        echo "ERROR: Unsupported host platform $(uname -s)-$(uname -m)" >&2
        exit 1
        ;;
esac

TOOLCHAIN_BIN="${NDK_HOME}/toolchains/llvm/prebuilt/${HOST_TAG}/bin"
export CC_aarch64_linux_android="${TOOLCHAIN_BIN}/aarch64-linux-android${ANDROID_API}-clang"
export AR_aarch64_linux_android="${TOOLCHAIN_BIN}/llvm-ar"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="${CC_aarch64_linux_android}"

if [[ ! -d "${TINYASR_SRC}" ]]; then
    mkdir -p "$(dirname "${TINYASR_SRC}")"
    git clone --depth 1 https://github.com/dkaraush/tinyasr.git "${TINYASR_SRC}"
fi

echo "==> Adding Rust target aarch64-linux-android..."
rustup target add aarch64-linux-android

echo "==> Building libtinyasr.a (release, --features c-api)..."
(
    cd "${TINYASR_SRC}"
    RUSTFLAGS="${EXTRA_RUSTFLAGS}" cargo build --release --target aarch64-linux-android --features c-api
)

LIB_A="${TINYASR_SRC}/target/aarch64-linux-android/release/libtinyasr.a"
if [[ ! -f "${LIB_A}" ]]; then
    echo "ERROR: Expected static library missing at ${LIB_A}" >&2
    exit 1
fi

echo "==> Configuring & building libtinyasr-jni.so (arm64-v8a, 16 KB page aligned)..."
rm -rf "${BUILD_DIR}"
cmake -S "${SCRIPT_DIR}" -B "${BUILD_DIR}" \
    -DCMAKE_TOOLCHAIN_FILE="${NDK_HOME}/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI=arm64-v8a \
    -DANDROID_PLATFORM="android-${ANDROID_API}" \
    -DCMAKE_BUILD_TYPE=Release \
    -DTINYASR_ROOT="${TINYASR_SRC}" \
    -DTINYASR_LIB="${LIB_A}" \
    -DTINYASR_INCLUDE_DIR="${TINYASR_SRC}/include"

cmake --build "${BUILD_DIR}" --config Release -j

BUILT_SO="${BUILD_DIR}/libtinyasr-jni.so"
if [[ ! -f "${BUILT_SO}" ]]; then
    echo "ERROR: Expected shared library missing at ${BUILT_SO}" >&2
    exit 1
fi

echo "==> Verifying 16 KB ELF LOAD segment alignment..."
readelf -l "${BUILT_SO}" | grep -E "LOAD|Align" || true
if ! readelf -lW "${BUILT_SO}" | awk '/LOAD/ {print $NF}' | grep -vqE '^0x(1000|2000|400|800)$'; then
    echo "WARNING: One or more LOAD segments may not be 16 KB aligned! Inspect readelf output above." >&2
    exit 1
fi

mkdir -p "${OUTPUT_SO_DIR}"
cp -f "${BUILT_SO}" "${OUTPUT_SO_DIR}/libtinyasr-jni.so"
echo "==> Done! Installed ${OUTPUT_SO_DIR}/libtinyasr-jni.so"
