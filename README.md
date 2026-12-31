# AndiVo

**Offline Persian and English voice typing for Android.**

AndiVo adds a floating microphone control above your existing Android keyboard. It records speech locally, transcribes it on-device, and inserts the result into the focused text field.

AndiVo is **not a keyboard (IME)** and does not replace Gboard, Xiaomi Keyboard, Samsung Keyboard, or another input method. It uses an Android Accessibility Service to display and operate the floating control.

## Features

- Offline Persian and English speech recognition with TinyASR.
- Automatic language selection between Persian and English using TinyLID.
- Floating microphone control displayed above the software keyboard.
- Drag-and-drop positioning; the selected position is saved across sessions.
- Short slide/fade animations from the nearest screen edge.
- Live seven-bar audio equalizer driven by microphone input levels.
- Optional automatic stop after a configurable period of silence.
- Adjustable speech-detection sensitivity (1–10).
- Text insertion into the currently focused editable accessibility node, where the target app supports the required accessibility actions.
- Local audio processing; recorded audio is not uploaded.

## Requirements and first-time setup

1. Install the ARM64 Android debug APK.
2. Open AndiVo and grant microphone permission.
3. Tap **Download offline models**. Internet access is required for this initial download only.
4. Enable **AndiVo voice button** in Android Accessibility settings.
5. Open an app, focus a regular text field, and show your preferred keyboard.
6. Tap the AndiVo microphone button above the keyboard to start recording. Tap it again to stop and insert the transcription.
7. Drag the floating control to change its position; AndiVo remembers it.

The following model files are downloaded and decompressed into AndiVo's private app storage:

- `en-fa.tzf.gz`
- `silero_vad.onnx.gz`
- `tinylid.bin.gz`

After the models have been downloaded, speech recognition works offline.

## Recording settings

AndiVo provides two independent controls for optional silence-based automatic stopping:

- **Silence duration:** choose how long silence must continue before recording stops. The default is 3 seconds.
- **Speech sensitivity:** choose a level from 1 to 10. Higher sensitivity detects quieter sounds as speech, so the silence timer is less likely to start while quiet speech is present. In noisy environments, try a lower level.

The default sensitivity is 6. Both settings are saved on the device.

## Build from source

The GitHub Actions workflow builds the TinyASR Rust static library for `arm64-v8a` and packages the Android debug APK. Download the `AndiVo-debug-arm64` artifact from a successful workflow run:

[GitHub Actions — Android debug build](https://github.com/Mehrdad32/AndiVo/actions/workflows/android.yml)

### Local prerequisites

- JDK 17
- Android SDK and NDK 27.2.12479018
- CMake 3.22.1
- Gradle 8.9
- Rust stable with the `aarch64-linux-android` target

### Build commands

```bash
git clone https://github.com/Mehrdad32/AndiVo.git
cd AndiVo
git clone --depth 1 https://github.com/dkaraush/tinyasr.git native/tinyasr
rustup target add aarch64-linux-android
cargo build --manifest-path native/tinyasr/Cargo.toml --target aarch64-linux-android --release --features c-api
gradle :app:assembleDebug
```

## Technical notes and limitations

- The microphone control uses `TYPE_ACCESSIBILITY_OVERLAY`, not a regular `TYPE_APPLICATION_OVERLAY`; regular application overlays are placed below the IME.
- Window scanning uses an independent polling loop as well as a throttled accessibility-event callback. A short grace period handles transient IME window hand-offs.
- Overlay attachment and removal are tracked across service instances. Lifecycle events are logged under the `AndiVoOverlay` tag.
- Entrance and exit animations last 100 ms. Animation coordinates are temporary and do not overwrite the saved drag position.
- Audio is captured as mono 16 kHz PCM. Longer recordings are passed to TinyASR in bounded 5-second chunks, with completed transcription pieces drained between pushes.
- TinyASR accepts one recognition language per recording. TinyLID selects either Persian (`fa`) or English (`en`) for the whole recording; mixed-language code-switching within a sentence is not guaranteed.
- Text insertion relies on Android accessibility actions because a third-party app cannot access another app's `InputConnection`. Some apps and editors restrict these actions. Secure and password fields are intentionally excluded.
- Placeholder text is excluded using accessibility hint metadata, including when an editor reports the hint concatenated with existing field content. Selection offsets are adjusted after removing the hint prefix.
- This is an experimental prototype; behavior can vary between Android versions, keyboards, and target apps.

### Upstream projects and model

- [TinyASR](https://github.com/dkaraush/tinyasr)
- [TinyASR en-fa model](https://huggingface.co/TelegramMessenger/TinyASR)

The model is licensed under GPL-3.0-or-later. Review the upstream project and model repository for their licensing terms.

## Changelog

### 0.1.11

- Hardened placeholder handling when Android accessibility reports the hint as a prefix of the field text; preserved the remaining field content and adjusted cursor/selection offsets before insertion.
- Added a persistent speech-detection sensitivity setting from 1 to 10 for silence-based automatic stopping.
- Set the default sensitivity to 6, keeping the detection threshold close to the previous default behavior.
- Kept speech sensitivity independent from the silence-duration setting.
- Retained chunked TinyASR processing for longer recordings.

### 0.1.10

- Changed native TinyASR input handling to push recorded audio in 5-second chunks.
- Drained available transcription output between chunk pushes and after finalization.
- Added native diagnostics for recording duration, sample count, detected language, and speech sample count.
