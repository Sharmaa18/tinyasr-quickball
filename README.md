# TinyASR Quick Ball (Android • English + Hindi)

A lightweight floating **Quick Ball** overlay for Android powered by [`dkaraush/tinyasr`](https://github.com/dkaraush/tinyasr) (Apache-2.0) — completely **offline on CPU** with **English (`en`)** and **Hindi (`hi`)** support.

## Features

- **Draggable Quick Ball** floating over any app with smooth edge-snapping and a corner **`EN` / `HI` badge**
- **One-tap dictation**: tap the ball to start listening (pulses red with live partial text), tap again to stop and auto-insert
- **Quick `EN` / `HI` toggle**: long-press the ball (or tap the chips on the expanded pill) to switch between English and Hindi
- **Auto-insert at cursor** via `AccessibilityService` (`ACTION_SET_TEXT` / `ACTION_PASTE`), with automatic **Clipboard fallback** if no text box is focused
- **Low RAM footprint**: keeps only one language pack loaded at a time (~120 MiB RAM), pins worker thread to big CPU cores
- **Offline models** (~65 MiB total compressed):
  - `en-ru-uk.tzf.gz` (~31.9 MiB) — English
  - `hi-mr-ur.tzf.gz` (~30.4 MiB) — Hindi
  - `silero_vad.onnx.gz` (~1.9 MiB) — Silero VAD (required)
  - `tinypar.tpar.gz` (~0.7 MiB) — paragraph formatting (optional)

> **Note:** TinyASR recognizes **one language per session**. Switch between **EN** and **HI** right on the Quick Ball pill when changing languages.

---

## Build & Install on Your Phone

> This project was generated in an offline build sandbox (no outbound `github.com` / Maven access and no Android NDK installed there), so run the build script once on your computer (Linux/macOS, or WSL2 on Windows).

### 1. Prerequisites

- **Rust** (`rustup`, `cargo`, `rustc`) — <https://rustup.rs>
- **Android Studio / Android SDK** with:
  - `platforms;android-35`
  - `build-tools;35.0.0`
  - `ndk;27.2.12479018` (or any NDK r26+)
  - `cmake;3.22.1`
- **JDK 17+** and **Gradle 8.10+** (or open the folder directly in Android Studio after step 2)

```bash
export ANDROID_HOME="$HOME/Android/Sdk"
sdkmanager "platforms;android-35" "build-tools;35.0.0" "ndk;27.2.12479018" "cmake;3.22.1"
```

### 2. Build the APK

```bash
cd tinyasr-quickball
chmod +x build-android.sh

# Option A: Small APK (downloads EN + HI models inside the app on first launch)
./build-android.sh

# Option B: Fully offline APK with EN + HI + VAD + tinypar bundled (~70 MiB)
./build-android.sh --bundle-models

# Optional: install directly onto a USB-connected Android phone
./build-android.sh --bundle-models --install
```

The debug APK will be at:
`app/build/outputs/apk/debug/app-debug.apk`

---

## First-Time Phone Setup

1. Open **TinyASR Quick Ball**.
2. Grant **Microphone** permission (and Notifications on Android 13+ so the foreground indicator works).
3. Tap **Allow** next to **Display over other apps**.
4. *(Recommended for auto-insert)* Tap **Enable** next to **Auto-Insert (Accessibility)** and enable **TinyASR Quick Ball Auto-Insert**.
   - On **Android 13+** with a sideloaded APK: if the Accessibility toggle is greyed out, go to **Settings → Apps → TinyASR Quick Ball → ⋮ (top right) → Allow restricted settings**, then come back and enable it.
5. If you didn't use `--bundle-models`, tap **Download EN + HI (~65 MiB)** once.
6. Tap **Start Quick Ball**.

## Controls

| Action | Result |
| --- | --- |
| **Tap Quick Ball** | Start / stop recording (inserts text at cursor or copies to clipboard) |
| **Long-press Quick Ball** | Expand / collapse the pill without starting recording |
| **Tap `EN` / `HI` chip** | Switch between English and Hindi immediately |
| **Drag Quick Ball** | Move anywhere; releases smoothly snap to left/right screen edge |
| **Tap `×` on pill** (or notification **Hide**) | Hide the Quick Ball and stop the service |

## Architecture

- [`QuickBallService.kt`](app/src/main/java/com/tinyasr/quickball/QuickBallService.kt) — Foreground microphone service, draggable overlay, pulse animation, FIFO audio channel
- [`QuickBallAccessibilityService.kt`](app/src/main/java/com/tinyasr/quickball/QuickBallAccessibilityService.kt) — Hint-safe `ACTION_SET_TEXT` / `ACTION_PASTE` insertion with clipboard fallback
- [`TinyAsrEngine.kt`](app/src/main/java/com/tinyasr/quickball/TinyAsrEngine.kt) — Single-threaded pinned worker managing EN/HI model lifecycle
- [`tinyasr_jni.c`](app/src/main/cpp/tinyasr_jni.c) — JNI bridge to `tinyasr` v10 C API with big-core `sched_setaffinity` pinning
- [`ModelManager.kt`](app/src/main/java/com/tinyasr/quickball/ModelManager.kt) — Atomic Hugging Face `.gz` downloader and bundled-asset extractor
- [`TranscriptAssembler.kt`](app/src/main/java/com/tinyasr/quickball/TranscriptAssembler.kt) — JSON event parser (`commit`, `partial`, `replace`, `eou`, `join`)
