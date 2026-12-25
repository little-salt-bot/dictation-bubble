# Confide

Android dictation that runs the speech model on the phone. A floating bubble
appears while the keyboard is open, and a Quick Settings tile does the same job
with the keyboard closed. Text goes into the focused field, or the clipboard.

Local only: the app never talks to a pad or another device. The only network
call is the one-time model download.

## What is in the app

- `android/` — the Android app, package `com.nacly.dctbubble`.
  - `bubble/KeyWatcherService.kt` — accessibility service: finds the IME window,
    draws the bubble as a `TYPE_ACCESSIBILITY_OVERLAY` window, inserts text with
    `ACTION_PASTE` at the cursor. The transcript stays on the clipboard unless
    Settings > Clear clipboard after paste is on: then the clipboard is emptied
    0.8 s after the paste.
  - `bubble/ConfideImeService.kt` — dictation-only keyboard. While it is the
    current keyboard, `commitText` puts text at the cursor with no clipboard.
    Settings > Keyboard bar off: it draws nothing, so the screen keeps its height.
    Settings > Switch keyboard for a take: the bubble flips the default IME to this
    keyboard for the take and back, so commitText works with Gboard too. Needs
    WRITE_SECURE_SETTINGS: adb shell pm grant com.nacly.dctbubble \
    android.permission.WRITE_SECURE_SETTINGS
    During such a take the keyboard space holds the take panel: a large icon that
    bounces with the voice, a tap on it to finish, and a back arrow top left to
    drop the take. The icon rests at bubble size (56 dp) and jumps to the panel
    maximum on a loud syllable.
  - `bubble/DictationService.kt` — microphone foreground service. Owns one
    `AudioCapture` and one `Transcriber` for every take.
  - `bubble/DictationTileService.kt` — Quick Settings tile "Confide".
  - `bubble/BubbleView.kt` — the floating icon and its three states. Settings > Size
    sets its scale from 50% to 350% and Settings > Opacity sets it from 10% to 100%.
  - `Transcriber.kt` — three ONNX graphs (Cohere Transcribe 2 Nano), same model
    as the desktop transcriber.

## Permissions

- Microphone — required.
- Notifications — the recording foreground notification.
- Accessibility service — optional. It draws the bubble and types the text.
  Off: the tile still records and the transcript goes to the clipboard.
- No "display over other apps" grant: the bubble is an accessibility overlay.

## Build

```bash
cd android
./gradlew assembleDebug          # debug APK
./gradlew assembleRelease        # signed release APK
```

Signing reads `DCTBUBBLE_STORE_FILE`, `DCTBUBBLE_STORE_PASSWORD`,
`DCTBUBBLE_KEY_ALIAS`, `DCTBUBBLE_KEY_PASSWORD` from `android/local.properties`
(gitignored). Keystore path and password are in `gopass homelab/dctbubble/release-keystore`.

## Model

The encoder and decoder graphs (~456 MB) download once from
`little-salt-bot/dictation-handset-models` `model-v1`. `features.onnx`,
`vocab.txt` and `prompt_ids.json` ship in the APK.

## Install and test

```bash
adb install -r app/build/outputs/apk/release/app-release.apk
adb shell settings put secure enabled_accessibility_services \
  com.nacly.dctbubble/com.nacly.handset.bubble.KeyWatcherService
adb shell settings put secure accessibility_enabled 1
adb logcat -s KeyWatcherService DictationService Inserter
```
