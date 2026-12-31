# AndiVo

**Offline Persian + English voice typing overlay for Android based on Telegram VTT model.**

AndiVo is not a keyboard and does not replace Gboard, Xiaomi Keyboard, Samsung Keyboard, or any other IME. It uses an Android Accessibility Service to show a microphone control above the currently visible software keyboard.

## Prototype scope

- Detect the on-screen input method window.
- Display a compact AndiVo microphone control above the keyboard using TYPE_ACCESSIBILITY_OVERLAY.
- Drag the control anywhere on screen; its position is saved across keyboard sessions and app restarts.
- Animate the control in from, and out toward, the nearest screen edge without changing its saved position.
- Show a live seven-bar equalizer driven by RMS/peak levels measured from captured PCM audio.
- Keep the control stable across short IME window transitions and retry transient overlay attachment failures.
- Capture mono 16 kHz audio locally.
- Detect the dominant spoken language (Persian or English) with TinyLID.
- Transcribe on-device with TinyASR and the en-fa model.
- Insert the result into the focused editable accessibility node, preserving the current selection when the target supports ACTION_SET_TEXT and excluding placeholder text from the existing field content.

This is an experimental prototype. Android apps can restrict accessibility text actions, and secure/password fields are intentionally excluded. The initial language detector chooses one language per recording; mixed Persian-English code-switching inside one sentence is not yet guaranteed.

## First run

1. Install the debug APK on an ARM64 Android phone.
2. Open AndiVo and grant microphone permission.
3. Tap Download offline models. The first download needs internet; transcription after download is offline.
4. Enable AndiVo voice button in Android Accessibility settings.
5. Open any app, focus a normal text field and open your existing keyboard.
6. Look for the round green AndiVo microphone button immediately above the keyboard. Tap once to start recording; the equalizer responds to the live microphone signal. Tap again to stop and insert the transcription. Drag the green control to reposition it; the location is remembered.

The app downloads and decompresses these files into private app storage:

- en-fa.tzf.gz
- silero_vad.onnx.gz
- tinylid.bin.gz

Audio is not uploaded. The model files remain in the app's private storage.

## Build

The GitHub Actions workflow builds the TinyASR Rust static library for arm64-v8a, then packages the Android debug APK. Download the AndiVo-debug-arm64 artifact from the latest successful workflow run.

Local prerequisites: JDK 17, Android SDK/NDK 27.2.12479018, CMake 3.22.1, Gradle 8.9, Rust stable with the aarch64-linux-android target.

Commands:

    git clone https://github.com/Mehrdad32/AndiVo.git
    cd AndiVo
    git clone --depth 1 https://github.com/dkaraush/tinyasr.git native/tinyasr
    rustup target add aarch64-linux-android
    cargo build --manifest-path native/tinyasr/Cargo.toml --target aarch64-linux-android --release --features c-api
    gradle :app:assembleDebug

## Technical notes

- The overlay is an Accessibility overlay, not a regular TYPE_APPLICATION_OVERLAY; regular application overlays are placed below the IME.
- Window scanning runs on an independent polling loop as well as a throttled accessibility-event callback.
- A short grace period protects against transient IME window hand-offs. Window-query failures no longer cause the microphone control to be hidden immediately.
- Overlay ownership is guarded across service instances; attachment and removal are tracked explicitly and lifecycle events are logged under the AndiVoOverlay tag. Focused input is captured before transcription and refreshed before insertion to reduce focus-loss races.
- Overlay entrance and exit use 100 ms slide/fade animations from/to the nearest physical screen edge; animation coordinates are temporary and do not overwrite the persisted drag position.
- Text insertion uses Android accessibility actions because a third-party app cannot obtain another app's InputConnection. Placeholder text is excluded using AccessibilityNodeInfo hint metadata before preserving and replacing the actual field content. Support therefore depends on the target app and editor implementation.
- TinyASR accepts one language per recognition. TinyLID selects either fa or en for the whole recording in this prototype.
- The model is GPL-3.0-or-later. See the upstream TinyASR project at https://github.com/dkaraush/tinyasr and model repository at https://huggingface.co/TelegramMessenger/TinyASR.

## Project status

Prototype v0.1.11 — Feeds recorded audio to TinyASR in 5-second chunks and drains completed transcription pieces between pushes. Adds a persistent 1–10 speech-detection sensitivity setting for silence auto-stop; higher values detect quieter speech. The default level 6 keeps the threshold close to the previous 0.012 RMS value. Validate longer dictation and sensitivity in different noise conditions on device.
