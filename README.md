<p align="center">
  <img src="docs/swype-logo-v3.png" alt="Swype" width="120">
</p>

# Swype

**Say it. It taps.**

Swype lets the AI you already talk to see and use your Android phone, the way Freefall and Skydive do on a computer. Your bot watches the screen as it changes, taps, types, scrolls and opens apps, and asks you before anything you can't undo.

**Connecting an agent? Send it [CONNECT.md](CONNECT.md).** It explains the setup, so you don't have to.

Version `0.3.12`: **smarter screen-aware control, cleaner voice pronunciation, live energy orb & subtle haptics.** When you refer to something on screen ("tap the second one", "hit send", "toca el primero"), Swype passes compact numbered on-screen elements straight to Qwen3 so it picks the exact visible button on the first try; if a local tap isn't found or doesn't change the screen, Swype replans once using the fresh screen elements (still honoring every safety gate). Pre-TTS phonetic normalization makes Piper pronounce mixed-language app/tech names and symbols cleanly in both English and Spanish (`Swype`, `WhatsApp`, `YouTube`, `Wi-Fi`, `ChatGPT`, `Bluetooth`, `€`, `%`, `°C`) while keeping captions clean. The call orb now reacts smoothly in real time to live mic and speech audio energy with distinct warm states, subtle system-respecting micro-haptics fire on speech start, replies, button taps, and screen taps, and loudspeaker barge-in checks partials every 500 ms without relaxing echo protection.

Version `0.3.11`: **feels human, not robotic (second S23+ test).** No more green ✓ / red ✗ "check" badges after every action and no hard orange frame: the target gets a soft glow that springs in and melts away, taps leave two soft concentric rings, and swipes are curved thumb flicks inside the real list with a fingertip trail (the instant page-jump scroll is only a fallback). The fixed 220 ms pause before each tap is now a 90 ms glance. The voice talks like a friend: a warmer persona for the on-device model (one or two short sentences, no "Certainly" / "As an AI"), the last 8 exchanges kept so follow-ups make sense, a quick varied cue when a job takes a moment ("On it.", "Voy.") and a varied, plain-words ending ("There you go.", "Listo.", "Hmm, I can't find Send on the screen."). A more natural English voice (Piper `en_US-libritts_r-medium`, replaces `amy`), livelier prosody, breath-sized gaps between sentences and click-free fades. Folds in the swarm branches: calm UI polish, MCP auto-naming + event-driven `run_and_wait`, and S23+ audio hardening.

Version `0.3.10`: **fixes from the first real-phone test (Galaxy S23+).** The voice is heard again: on the loudspeaker Swype no longer hears its own voice and cuts itself off (it now stops only for words that aren't its reply; with headphones it still stops as soon as you talk), the loudspeaker route is checked and corrected, the call volume is raised to at least 70% during a call and the volume keys control it, the voice plays as 16-bit audio at a clearer level, and any sentence the neural voice can't say is said by Android's voice instead. It hears you better: a more sensitive speech detector (0.35) that waits 0.6 s before ending your turn, the clean speech-recognition mic with headphones, no extra noise suppressor on the call mic, quiet speech raised before Whisper, and a mic that goes silent is opened again. Cleaner round buttons on the call screen (white discs, 24dp icons, a balanced eye on the right, a white stop square) and a real gear icon top right.

Version `0.3.9`: **a live voice agent for the phone, fully offline, any AI.**

- **Talks like a call.** One always-open microphone stream (voice-call source, the phone's echo canceller and noise suppressor), [Silero VAD](https://github.com/snakers4/silero-vad) and [Whisper](https://github.com/openai/whisper) base (English + Spanish, language detected each turn) hear you; [Piper](https://github.com/rhasspy/piper) neural voices answer sentence by sentence. Start talking and its voice stops at once (barge-in); if it was only noise it carries on. All run on the phone by [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx); Android's own recognizer and TTS are used only if the neural engine can't load.
- **Natural commands.** "Can you scroll Instagram", "scroll en Instagram", "open WhatsApp and scroll", "abre WhatsApp", "go back", "search for flamenco on YouTube" run offline. The bundled Qwen3-1.7B answers with structured actions (`OPEN`, `SCROLL`, `OPEN_SCROLL`, `TAP`, `TYPE`, `BACK`, `HOME`, `SEARCH`, `SCREEN`, `BIG …`) that are parsed, not guessed. It never dead-ends on "I didn't understand": it asks the model, the connected AI, or one short question.
- **Any AI, one scan.** The assistant takes the name of whichever AI connects (Claude, ChatGPT, Grok Bot, Cursor…; plain "Swype" until one does) and the wake name accepts how speech recognition mishears it ("raven", "the raven", "brave in" for Draven). `swype.py pair-link --qr` (or the MCP tool `swype_pair_link`) prints a QR code: scan it with the phone camera, or tap / copy the `swype://pair` link, then tap *Connect*.
- **Two taps to set up.** First open walks you to Accessibility, then the microphone. Then it's ready.
- **Quieter screens.** Voice first: one big button, icons instead of text.

Everything inside one APK (about 1.2 GB, mostly the Qwen3 model): the voice models are fetched at build time by the `fetchVoice` Gradle task (kept out of git, cached in `.voice-cache/`).

Version `0.3.8`: **continuous, not step by step.** While a task or call is on, Swype watches the screen from accessibility events (re-reading only the windows that changed, plus a short refresh), acts on the newest screen, and checks each action against a screen read after it. Speak again to stop it or change course mid-task; old steps are dropped. A phone task can start on partial speech. The call keeps listening while Swype works in other apps. On screen: a small draggable pill (icon + a word, ■ to stop), a box on the element it is about to use, a ripple where a tap was really sent, and ✓ only once the screen shows it worked. With headphones you can talk over its voice. All on the phone; no cloud voice.

Version `0.3.2`:

- **A small version of your bot lives on the phone.** It's named after whichever bot the phone is connected to ("Mini Draven" on a phone paired with Draven), and the name changes when the bot changes. Your bot can hand it work (now, later, or repeating) and teach it skills. It keeps doing those phone tasks offline. Anything it can't do alone, it keeps for the full bot.
- **Live view.** While your bot is connected, the phone pushes every screen change by itself, including text as you type it. On the computer, a small local server streams that screen to a page and an event feed.
- **MCP is the link.** `tools/swype.py mcp` holds the live session open and includes the mini agent and the live stream as tools.
- **Connection is one Android switch.** Install, allow accessibility, done. A phone that's already paired connects by itself. A brand-new phone shows one row, *Send to your agent*, and the agent finishes pairing. Nobody copies a code.
- **"Hey Draven".** With listening on, saying your bot's name opens its chat app and taps its *start voice chat* button, if one is on screen. Recognition stays on the phone, and the notification is a bare icon.
- **Calmer, lighter look**, with the same Swype mark.

<p align="center"><img src="screens/after-0.3.2-first-launch.png" alt="First launch" width="32%"> <img src="screens/after-0.3.2-main.png" alt="Connected" width="32%"></p>

The screens above are rendered from the real layouts (Paparazzi). The APK builds and all tests pass, but **0.3.2 has not been tried on a physical phone yet.**

## Install and connect

1. On the phone, download the APK and tap **Install** (Android 8 or later). It installs over older versions and keeps your settings.
2. Open Swype. It takes you straight to the two things Android makes you allow yourself: **Accessibility → Swype Controller → On → Allow** (on Android 13+, if the switch is greyed out, *App info → ⋮ → Allow restricted settings* first; the app links you there), then the **microphone**.
3. Connect your AI: have it run `swype.py pair-link --qr` (or call `swype_pair_link`) and scan the QR with the phone camera, or tap / copy the `swype://pair?…` link it sends. A phone that was paired before connects by itself. A new phone can also tap **Send to your agent**.

**What Android still makes you tap:** the accessibility switch. Only if you turn on listening: the microphone and notification permission dialogs. Swype can't grant these for you, and it doesn't try to.

## For the bot: MCP

```
python3 tools/swype.py mcp            # MCP server on stdio (needs python3 + cryptography; websockets optional)
```

Register it with your agent as a stdio MCP server, for example `claude mcp add swype -- python3 /path/to/swype/tools/swype.py mcp`, or the equivalent in your agent's settings.

| Tool | What it does |
|---|---|
| `swype_pair_join` | Pairs a **new** phone from the note it forwarded (`…&from=phone`). Not needed once the phone is paired. |
| `swype_pair_link` | The other way around: a one-time link for the user to tap. Pairing finishes in the background. |
| `swype_stream` | **Mini server for live streaming.** Starts a local page and a server-sent-event feed of the phone's screen as it changes (127.0.0.1 only, with a random key). |
| `swype_mini` | The small on-phone version of the bot: its name, skills, jobs, and the tasks it kept for the bot. |
| `swype_mini_handoff` | Gives it a job: `task`, optionally `in_seconds`, `at` or `repeat_minutes` (15 or more). It accepts only what it can run offline. |
| `swype_mini_teach` / `swype_mini_forget` | Adds or removes a skill: a name, phrases, and plain steps it runs offline. |
| `swype_mini_cancel` / `swype_mini_claim` | Cancels a job, or takes the tasks it kept for the bot. |
| `swype_watch` | Starts (or renews) the live session and returns the current screen. |
| `swype_screen` | The screen as last pushed by the phone. Instant while watching. |
| `swype_act` | One action or `{actions:[…]}`: `tap {index\|label\|x,y}`, `long_press`, `type {text, index\|label, submit}`, `scroll {direction}`, `back`, `home`, `open {app}`, `enter`, `wait {ms}`. Returns the new screen. |
| `swype_wait_event` | Waits for pushed events: `screen` (full or delta, with `typing`), `confirm`, `answer`, `task`, `wake`, `bye`. |
| `swype_set_wake_name` | Changes the name the phone listens for. It never turns the microphone on. |
| `swype_run_task`, `swype_task_status`, `swype_stop_task`, `swype_observe`, `swype_ping`, `swype_unwatch` | As before. |

The CLI uses the same session: `swype.py session` keeps one open (and prints its live-stream URL), and `swype.py act open WhatsApp`, `act tap 3`, `act type "hola" --into 7`, `screen` and `events --wait 10` go through it.

### How it connects

- **Relay (always).** Both sides connect outward to a free ntfy relay (`https://ntfy.sh` by default). The phone needs no open port. One stream stays open, and posts reuse one kept-alive connection.
- **Direct link (when possible).** If `cloudflared` is installed on the computer, the session opens a free Cloudflare quick tunnel and offers it to the phone. The phone dials out to it over WebSocket, which avoids per-message setup and the relay's daily limit. If the tunnel can't be reached, everything stays on the relay.
- **Encryption.** Every message on either path is gzip + AES-256-GCM sealed with the pair-code key. Forged, tampered, replayed and stale commands are dropped.
- **Pairing.** A one-time token goes in a link, either one the phone makes (*Send to your agent*) or one the bot makes. The two sides do an ECDH (P-256) exchange over the relay, sealed with the token, and both derive the pair code. The code itself is never sent or shown. The token is useless after one use.
- **Lease.** Watching is a lease of up to 10 minutes that the bot renews. When it ends, the phone stops pushing. Turning remote control off ends everything at once.

### Limits of the free relay

ntfy.sh allows about 250 messages a day per IP address. Over the relay, the phone spaces pushed screen events at least 1.2 s apart, merges changes in between, and stops pushing after 170 events a day. Questions and answers still work after that. The computer renews the lease every 4 minutes. The direct link has none of these limits. You can also point both sides at your own ntfy server (*Advanced → Relay*, `--relay`).

## Wake word

- It's off by default. Turn it on in *Advanced*. Android asks for microphone and notification permission. Tap the *Hey …* row on the main screen to stop it.
- It listens for the **name of the bot this phone is paired with**. The bot sends its name when it connects, and can change it with `swype_set_wake_name`. You can override the name in *Advanced → Wake name*. If no bot has given a name and you haven't set one, it won't start.
- Recognition runs on the phone with the same offline engine as the call (Silero VAD + Whisper via sherpa-onnx); only stretches of speech are transcribed. No audio leaves the phone, and nothing is paid.
- Any name works: the match accepts sound-alikes and split words the recognizer produces ("the raven", "brave in" for Draven).
- Android requires a notification while any app listens, and only the system's own assistant is exempt. Swype keeps it to a bare icon: no title, no text, no button, minimum importance, silent, hidden on the lock screen. Android or One UI may still print "Swype" in the header, or its own "running" line. Android's green mic dot also shows.
- When it hears the name, it opens your bot's chat app (the Grok Bot app by default), then looks for that app's *start voice chat* button ("Iniciar un chat de voz") for up to 5 seconds and taps it. If the button isn't there, the app just stays open. The bot can turn the tap off (`swype_set_wake_name` with `call: false`), and so can you in *Advanced*.
- Android doesn't let a microphone service start by itself after a reboot. Open Swype once after restarting the phone.

## Safety

Taps that look like send, delete, pay, submit or buy, the keyboard's Enter (which can send), and typing into password or PIN fields all stop and ask you **Confirm / Cancel** on the phone. The bot gets a `confirm` event right away, and an `answer` event when you tap. **Stop** on the floating bar cancels everything.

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

Needs JDK 17 and Android SDK 34. The first build downloads the wake-word model (about 40 MB).

```
gradle testDebugUnitTest assembleDebug
python3 -m unittest discover -s tools/tests      # computer side: crypto, pairing, live session, MCP, CLI
python3 tools/tests/interop_kotlin.py            # real Kotlin RemoteLink/PairBootstrap vs swype.py (INTEROP_REAL=1: ntfy.sh)
gradle -Psnapshots recordPaparazziDebug          # renders the screens in screens/
```

The APK is written to `app/build/outputs/apk/debug/app-debug.apk`.

## Limits

- This is a debug build, signed with the Android debug key. The APK is about 1.2 GB: Qwen3-1.7B (~980 MB) plus the voice models (~230 MB) and sherpa-onnx (arm64 only).
- 0.3.10's voice fixes were checked in unit tests and the Piper voices on a computer (sherpa-onnx 1.13.8: 22050 Hz, audible output), not yet on the phone. On the loudspeaker, talking over Swype cuts its voice once the live caption shows your words (about a second), not instantly; with headphones it is instant. Logs: `adb logcat -s Swype/voice Swype/audio Swype/ears`.
- The direct link needs `cloudflared` and a network that allows Cloudflare tunnels. Where that's blocked, the relay limits above apply.
- Some phones (Samsung, Xiaomi) may still pause background apps. If your bot can't connect, open Swype once.
- Inter font: SIL Open Font License 1.1. sherpa-onnx and onnxruntime: Apache 2.0 / MIT. Whisper: MIT. Silero VAD: MIT. Piper voices: see each `MODEL_CARD` in `assets/voice/tts-*` (libritts_r: LibriTTS-R, CC BY 4.0; sharvard: CC BY 3.0). espeak-ng data: GPL-3.0. Qwen3: Apache 2.0.
