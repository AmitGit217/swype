<p align="center">
  <img src="docs/swype-logo-v3.png" alt="Swype" width="120">
</p>

# Swype

**Say it. It taps.**

Swype lets the AI you already talk to see and use your Android phone, the way Freefall and Skydive do on a computer. Your bot watches the screen as it changes, taps, types, scrolls and opens apps, and asks you before anything you can't undo.

**Connecting an agent? Send it [CONNECT.md](CONNECT.md).** It explains the setup, so you don't have to.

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
2. Open Swype. Android makes you grant one permission yourself: **Accessibility → Swype Controller → On → Allow**. On Android 13+, if the switch is greyed out, open *App info → ⋮ → Allow restricted settings* first. The app links you there.
3. That's it. A phone that was paired before connects by itself. On a new phone, tap **Send to your agent** and choose your agent's chat. The agent runs one command and the phone connects. The note carries a one-time link and no pair code.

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
- Recognition runs on the phone with [Vosk](https://alphacephei.com/vosk/) (Apache 2.0) and its small offline English model, which is downloaded at build time and bundled in the APK. No audio leaves the phone, and nothing is paid.
- When the name is in the model's dictionary ("draven" is), the recognizer listens only for the name. Other names fall back to an approximate sound-alike match, which is less reliable, and the app says "approximate".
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

- This is a debug build, signed with the Android debug key. The APK is about 60 MB because of the offline speech model.
- 0.3.2 has not been installed on a real phone yet. The live session was tested against the real Kotlin networking code acting as a phone, through a local relay and through ntfy.sh. The screens were rendered, not photographed.
- The direct link needs `cloudflared` and a network that allows Cloudflare tunnels. Where that's blocked, the relay limits above apply.
- Some phones (Samsung, Xiaomi) may still pause background apps. If your bot can't connect, open Swype once.
- The mini agent understands skills it was taught and explicit commands (tap, type, scroll, back, home, open, wait, read screen). It doesn't yet run a language model on the phone. Its brain is a pluggable chain, so a free on-device model can be added later. A chosen cloud model uses that provider's API on your own key.
- Inter font: SIL Open Font License 1.1. Vosk and its model: Apache 2.0.
