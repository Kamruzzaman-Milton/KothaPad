# TinyASR Native Runtime (`arm64-v8a`, 16 KB Page-Aligned)

This directory contains KothaPad's isolated JNI bridge for upstream **Telegram TinyASR** (`https://github.com/dkaraush/tinyasr`, Apache-2.0, C API **v10**).

Gradle builds in Google AI Studio **do not** run `cargo` or fail when Rust/NDK are absent. When `app/src/main/jniLibs/arm64-v8a/libtinyasr-jni.so` is not bundled, `TinyAsrNativeBridge.ensureLoaded()` degrades gracefully to `EngineReadinessStatus.MissingRuntime` with zero crashes.

## Upstream Model Files (Verified)
Downloaded directly from `https://huggingface.co/TelegramMessenger/TinyASR`:
- `models/bn.tzf.gz` (`35,834,382` bytes) — **Required** standalone Bengali INT4 model (decompressed on-device to `bn.tzf`, language code `"bn"`).
- `models/silero_vad.onnx.gz` (`1,936,861` bytes) — **Required** separate Silero VAD v5/v6 model (decompressed on-device to `silero_vad.onnx`, passed to `tinyasr_load_file`).
- `models/tinypar.tpar.gz` (`714,826` bytes) — **Optional** paragraph/line-break model (decompressed on-device to `tinypar.tpar`, loaded via `tinyasr_set_para_file`).

## Building `libtinyasr-jni.so` Locally (or in GitHub Actions)

Prerequisites:
- Rust toolchain (`rustup`, `cargo`, Rust 2024 edition support)
- Android NDK (r26d+ or r27+)
- CMake 3.22+
- `readelf` (`binutils`)

Run:
```bash
export ANDROID_NDK_HOME=/path/to/android-ndk
chmod +x native/tinyasr/build_android_arm64.sh
./native/tinyasr/build_android_arm64.sh
```

To optimize for newer ARMv8.2+ devices (dotprod / i8mm) instead of universal baseline NEON:
```bash
RUSTFLAGS="-C target-feature=+neon,+dotprod" ./native/tinyasr/build_android_arm64.sh
```

Output:
- `app/src/main/jniLibs/arm64-v8a/libtinyasr-jni.so` (verified 16 KB ELF LOAD alignment via `-Wl,-z,max-page-size=16384`).
- Does **not** touch `app/libs/sherpa-onnx-static-link-onnxruntime-2.0.4.aar`.
