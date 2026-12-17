<p align="center">
  <img src="docs/banner.png" alt="Swype, a Freefall-style controller for Android" width="100%">
</p>

# Swype

**Say it. It taps, types, and scrolls.**

Swype is an Android app in the spirit of Freefall and OpenAI Skydive, built for the phone. You type or say a task. The app reads the screen and taps, types, scrolls, goes back, and goes home.

Version `0.2.0` adds **remote control**: Draven, an agent on another computer, can observe the screen and run tasks while you talk, even when the phone is not on the same network. The debug APK builds and the unit tests pass. It has not been tried on a physical phone yet.

## What it can do

- **Free demo, no key.** Explicit commands work on the phone itself: tap a label, type text, scroll, go back, go home, open an app, read the screen.
- **Any model.** Pick OpenAI, Anthropic (Claude), Google Gemini, OpenRouter, or an OpenAI-compatible URL such as Ollama or LM Studio. You paste your own key. Demo mode needs none.
- **Remote control (new).** The phone connects *outward* to a free relay (`https://ntfy.sh` by default), so it never needs an open port. Everything is end-to-end encrypted with your pair code. Off until you turn it on.
- **Other local agents.** An Android broadcast, or a localhost endpoint over adb. Both are off by default and need the code.
- **Voice.** The microphone button uses the phone's own speech recognizer, when the phone has one.
- **Safety.** Before sending, deleting, paying, submitting a purchase, or typing into a password field, it stops and asks you to Confirm or Cancel on the phone. This also applies to remote tasks. Stop cancels the current task.

## Install

1. On the phone, open the [latest release](../../releases/latest) and tap `Swype-0.2.0.apk`.
2. If Android asks, allow installs from your browser, then tap **Install**. Android 8 or later. If you already have 0.1.0, this installs over it and keeps your settings.
3. Open **Swype**.

## Setup: the app walks you through it

The card at the top always shows one next step, with a button that opens the right screen:

1. **Turn on Swype Controller.** Tap *Open accessibility*, then Swype Controller, then On, then Allow. Swype reopens by itself. If the switch is greyed out (Android 13+), tap the link under the button, then the ⋮ menu, then **Allow restricted settings**, and try again. The app can't turn accessibility on for you.
2. **Turn on remote control.** One tap. You can also choose *Not now*.
3. **Keep Swype awake.** Tap *Allow* so Draven can reach the phone while the screen is off. You can skip this step.
4. **Send your pair code to Draven.** Tap *Share pair code*. The step ticks itself when Draven first connects.

## Pair the phone with Draven

On the phone: at setup step 4, tap **Share pair code**, or tap **Copy code**, and send it to Amit's computer privately. Don't post it anywhere public.

On the computer (needs Python 3 and `pip install cryptography`):

```
python3 tools/swype.py pair        # paste the code or shared text, press Enter, then Ctrl-D
python3 tools/swype.py ping        # should answer from the phone
```

The code is saved in `~/.config/swype/pair.json` (mode 600) and is never printed. Draven's tools:

```
python3 tools/swype.py observe                         # foreground app + numbered screen elements
python3 tools/swype.py run "open WhatsApp, tap Search" --wait 60
python3 tools/swype.py status                          # busy, result, waiting_for_user_confirm, log
python3 tools/swype.py stop
```

As an MCP server (tools `swype_observe`, `swype_run_task`, `swype_task_status`, `swype_stop_task`, `swype_ping`):

```
claude mcp add swype -- python3 /path/to/swype/tools/swype.py mcp
```

To revoke access, tap **New pair code** in Swype's settings, or turn remote control off. The old code stops working immediately.

**How it is protected.** Commands and replies are gzip + AES-256-GCM sealed with a key derived from the pair code. The relay only sees random topic names and ciphertext. Forged, tampered, replayed, or older-than-5-minutes commands are ignored. You can point both sides at your own ntfy server (the *Relay* field in Swype, `--relay` on the computer).

## Try it

```
open WhatsApp, tap Search, type "Mom"
home, open Chrome, tap Search, type "flamenco sevilla"
scroll down, scroll down, go back
```

Separate steps with commas, the word "then", or new lines. Free-form requests need a model selected in settings.

## Let a local agent send a task

The local agent connection is off by default. Turn it on in Settings and copy the code (the same one used to pair).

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
gradle testDebugUnitTest assembleDebug
python3 -m unittest discover -s tools/tests   # computer-side tool, uses a local fake relay
```

The APK is written to `app/build/outputs/apk/debug/app-debug.apk`.

## Limits

- This is a debug build, signed with the Android debug key.
- It has not been installed on a real phone yet. Remote control was tested with a simulated phone over a local relay and over ntfy.sh.
- The free ntfy.sh relay limits messages per day per IP address. Polling a long task uses one message about every 5 seconds.
- Some phones (Samsung, Xiaomi) may still pause background apps. If Draven can't connect, open Swype once.
- Demo mode only understands the explicit commands above.
- A chosen model uses that provider's API, which can cost money on your own key.
