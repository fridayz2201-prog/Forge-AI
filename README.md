# FORGE AI — Native Android Local LLM Workstation

Target device: **Xiaomi Poco X3 NFC** (Snapdragon 732G, Kryo 470, Adreno 618, 8GB RAM, ARM64 `aarch64`, Android 12+).

FORGE AI is an offline-first, security-hardened Android workstation for managing and running local GGUF language models using a **Rust core + `llama.cpp` C ABI bridge + Kotlin/Jetpack Compose UI + SQLite**.

## Environment & Build Honesty Note

This project archive was generated in a Linux sandbox environment without `rustc`/`cargo`, Android SDK/NDK, `clang`, `cmake`, or `gradle`. Therefore:
- Android APK compilation and Rust ARM64 compilation were **not** executed in the generation sandbox.
- All source files, Gradle scripts, CMake files, JNI bindings, Rust modules, and tests are included and ready for compilation once you provide the standard Android NDK + Rust + `llama.cpp` toolchain.

## Architecture

```
forge-ai/
├── rust_core/                 # Rust core library (libforge_core.so)
│   ├── src/
│   │   ├── lib.rs, config.rs, error.rs
│   │   ├── security/          # Path traversal guard, HTTPS-only URL checks, SHA-256
│   │   ├── hardware/          # /proc/meminfo, CPU arch/cores, live resource snapshot
│   │   ├── model/             # GGUF v1-v3 parser, Safetensors/ONNX detector, RAM estimator, registry, importer
│   │   ├── download/          # Async resumable HTTPS downloader (Range, .part, retry, verify)
│   │   ├── storage/           # SQLite database + storage analyzer + duplicate finder
│   │   ├── runtime/           # InferenceEngine trait, llama.cpp FFI, memory guard, auto-unload
│   │   ├── benchmark/         # Real wall-clock TTFT, tok/s, load time, RSS metrics
│   │   └── android/           # JNI bridge for com.forgeai.app.core.ForgeNative
│   └── tests/                 # Integration test suite
├── app/                       # Kotlin + Jetpack Compose Android UI (9 screens)
│   └── src/main/
│       ├── cpp/               # CMakeLists.txt + llama_bridge.h / llama_bridge.cpp (C ABI)
│       ├── java/com/forgeai/app/
│       │   ├── core/          # ForgeNative JNI bridge, Models, ForgeViewModel
│       │   └── ui/            # Material 3 dark/light theme, navigation, 9 screens
│       ├── res/               # Strings, themes, backup/data extraction XML
│       └── AndroidManifest.xml
└── scripts/
    └── build_rust_android.sh  # Cross-compile Rust core for aarch64-linux-android
```

## Hardware Optimization Defaults (Poco X3 NFC 8GB)

| Setting | Default | Rationale |
| --- | --- | --- |
| OS RAM Reserve | 2,560 MB | Keeps Android 12 + SystemUI + foreground apps stable |
| Safe Model Budget | `min(MemAvailable - 512 MB, Total - 2,560 MB)` | Never assumes full 8GB is usable |
| CPU Threads | 4 (Low-Mem) / 6 (Normal) | Avoids throttling all 8 Kryo 470 cores |
| Context Length | 1,024 (Low-Mem) / 2,048 (Normal) | Limits KV cache RAM footprint |
| GPU Acceleration | Off (CPU NEON default) | Adreno 618 OpenCL is not enabled without verification |
| Concurrent Models | 1 max | Single-model lock; auto-unload on memory pressure/idle |

Recommended models:
- **Optimal:** 0.5B–1.5B GGUF (`Q4_K_M`, `Q4_K_S`, `Q3_K_M`, `Q2_K`)
- **Good:** 2B–3B GGUF (`Q3_K_M`, `Q4_K_S`, `Q4_K_M` when `MemAvailable` allows)
- **Experimental:** 4B GGUF (`Q2_K`–`Q4_K_S` with confirmation warning)
- **Not Recommended:** 7B+ GGUF (exceeds safe budget on 8GB Poco X3 NFC)

## Building for Android ARM64

### Prerequisites
- JDK 17
- Android SDK (API 34) + Android NDK `26.3.11579264`
- Rust stable (`rustup target add aarch64-linux-android`)
- `cargo-ndk` (`cargo install cargo-ndk`)
- `git` (to pull `llama.cpp`)

> **Developing from an Android phone:** Because compiling `llama.cpp` + Rust + Jetpack Compose natively on a phone can exhaust RAM, the lightest workflow is running these exact commands on **GitHub Actions (free tier)**, a lightweight cloud VM, or Termux with swap if desired.

### Step 1: Add `llama.cpp`
```bash
mkdir -p third_party
git clone --depth 1 https://github.com/ggerganov/llama.cpp.git third_party/llama.cpp
```
*(If `third_party/llama.cpp` is omitted, the app still compiles cleanly, but the native bridge reports the inference backend as unavailable rather than faking output.)*

### Step 2: Build the Rust core library (`aarch64-linux-android`)
```bash
export ANDROID_NDK_HOME=/path/to/android-ndk
./scripts/build_rust_android.sh
```
This outputs `app/src/main/jniLibs/arm64-v8a/libforge_core.so`.

### Step 3: Build the Android APK
```bash
gradle assembleDebug
```
Or open the `forge-ai/` directory in Android Studio and run **Build > Build Bundle(s) / APK(s) > Build APK(s)**.

### Step 4: Install on Poco X3 NFC
```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```
Or transfer `app-debug.apk` to the phone and install with Android's package installer.

## First Successful Use Case

1. Open **FORGE AI** on your Poco X3 NFC.
2. Go to **Import** (or **Download**) and select a compatible `.gguf` model (e.g. a 0.5B–3B `Q4_K_M` model).
3. Inspect the automatic **compatibility check & estimated RAM**.
4. Open **Model Details** and tap **Load Model** (confirm if risk is elevated).
5. Switch to **AI Chat** and chat completely offline.

## Security Model

- Minimal permissions: `INTERNET` (used only when the user initiates HTTPS downloads).
- No broad external storage permissions; uses **Android Storage Access Framework (SAF)**.
- Strict path traversal rejection (`..`, null bytes, absolute path escape).
- HTTPS-only remote downloads with TLS certificate validation.
- Never executes imported or downloaded files or repository scripts.
- No telemetry, no analytics, no automatic cloud uploads.
- Explicit confirmation before destructive actions (delete model, clear chat) or elevated-risk model loads.

## Troubleshooting

- **`libforge_core.so` not found on startup:** Ensure `./scripts/build_rust_android.sh` placed `libforge_core.so` in `app/src/main/jniLibs/arm64-v8a/`.
- **Backend reports "llama.cpp not linked":** Clone `llama.cpp` into `third_party/llama.cpp` and rebuild with Gradle/CMake.
- **Model load rejected for insufficient RAM:** Close background apps, enable **Low-Memory Mode** in Settings, lower context length to `512`–`1024`, or choose a smaller quantization (`Q2_K` / `Q3_K_M`).
- **Thermal throttling during long chats:** Lower CPU threads in Settings from `6` to `4` (or `2`).
- **Out-of-memory during Gradle build:** Keep `org.gradle.jvmargs=-Xmx1536m` in `gradle.properties`.

## Running Rust Unit & Integration Tests

On any machine with Rust installed:
```bash
cd rust_core
cargo test
```
Tests cover: GGUF magic/metadata parsing, Safetensors/ONNX format detection, invalid file rejection, path traversal protection, HTTPS URL validation, SHA-256 verification, duplicate detection, SQLite CRUD, RAM estimation & compatibility verdicts, download resume offset tracking, model unload state, invalid settings rejection, and offline readiness.
