<p align="center">
  <img src="docs/banner.png" alt="Draven Phone, a Freefall-style controller for Android" width="100%">
</p>

# Draven Phone

**Say it. It taps, types, and scrolls.**

Draven Phone is an Android app in the spirit of Freefall and OpenAI Skydive, built for the phone. You type or say a task. The app reads the screen and taps, types, scrolls, goes back, and goes home.

It is a first version, `0.1.0`. The debug APK builds, and 13 unit tests pass. It has not been tried on a physical phone yet.

## What it can do

- **Free demo, no key.** Explicit commands work on the phone itself: tap a label, type text, scroll, go back, go home, open an app, read the screen.
- **Any model.** Pick OpenAI, Anthropic (Claude), Google Gemini, OpenRouter, or an OpenAI-compatible URL such as Ollama or LM Studio. You paste your own key. Demo mode needs none.
- **Other agents.** Another agent can send a task with an Android broadcast, or through a localhost endpoint you turn on. Both are off until you enable them, and both need the token shown in Settings.
- **Voice.** The microphone button uses the phone's own speech recognizer, when the phone has one.
- **Safety.** Before sending, deleting, paying, submitting a purchase, or typing into a password field, it stops and asks you to Confirm or Cancel. Stop cancels the current task.

## Install

1. Download `DravenPhone-0.1.0.apk` from the [latest release](../../releases).
2. On the phone, allow installs from the browser or files app you used to download it.
3. Open the APK and install it. This works on Android 8 or later, including Samsung and other Android phones.
4. Open **Draven Phone**, then turn on **Draven Phone Controller** in Accessibility settings.
5. If Android says the setting is restricted, open Settings, then Apps, then Draven Phone, then the menu, then **Allow restricted settings**, and turn the service on again.

The app cannot turn accessibility on by itself.

## Try it

```
open WhatsApp, tap Search, type "Mom"
home, open Chrome, tap Search, type "flamenco sevilla"
scroll down, scroll down, go back
```

Separate steps with commas, the word "then", or new lines. Free-form requests need a model selected in settings.

## Let another agent send a task

The agent connection is off by default. Turn it on in Settings and copy the token.

Broadcast:

```
adb shell am broadcast -a com.draven.phonecontroller.RUN_TASK -n com.draven.phonecontroller/.TaskReceiver --es task "scroll down" --es token TOKEN
```

Local endpoint, from a computer connected with adb:

```
adb forward tcp:8765 tcp:8765
```

The endpoint listens on the phone only, at `127.0.0.1:8765`, and every request needs the token. The same Confirm or Cancel check still applies.

## Build

Needs JDK 17 and Android SDK 34.

```
./gradlew testDebugUnitTest assembleDebug
```

The APK is written to `app/build/outputs/apk/debug/app-debug.apk`.

## Limits

- This is a debug build, signed with the Android debug key.
- It has not been installed on a real phone yet.
- Demo mode only understands the explicit commands above.
- A chosen model uses that provider's API, which can cost money on your own key.
