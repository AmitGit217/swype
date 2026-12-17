<p align="center">
  <img src="docs/swype-logo-v3.png" alt="Swype" width="120">
</p>

# Swype

**Say it. It taps.**

Swype lets the AI you already talk to see and use your Android phone, the way Freefall and Skydive do on a computer. Your bot watches the screen as it changes, taps, types, scrolls and opens apps, and asks you before anything you can't undo.

Version `0.3.0` is the **live session** release:

- **It watches continuously.** While your bot is connected, the phone pushes every screen change by itself, including text as you type it, before you send it. It also pushes task results and Confirm / Cancel questions. Nothing is polled.
- **It acts directly.** Tap, type, scroll, back, home, open an app, press Enter. Each action runs at once, and the reply carries the new screen, so there's no separate "look" step. Over the free relay, one action round trip took about 0.2 s in tests (0.2.0 took about 2–3 s).
- **MCP is the link.** `tools/swype.py mcp` is an MCP server that holds the live session open. Your bot gets `swype_watch`, `swype_screen`, `swype_act`, `swype_wait_event` and more.
- **Pairing takes one tap.** Your bot sends you a one-time link. Tap it on the phone and you're connected. The pair code never shows up in the chat.
- **Wake word (optional).** Say your bot's name, for example "Draven", and Swype opens your bot's chat. It runs on the phone with a free offline model, and it's off until you turn it on.
- **A calmer look.** New design and the new Swype mark.

<p align="center"><img src="screens/compare-0.2.0-vs-0.3.0.png" alt="0.2.0 vs 0.3.0" width="100%"></p>

The screens above are rendered from the real layouts (Paparazzi). The debug APK builds and all tests pass, but **0.3.0 has not been tried on a physical phone yet.**

## Install and connect

1. On the phone, open the [latest release](../../releases/latest) and tap `Swype-0.3.0.apk`, then **Install**. Android 8 or later. It installs over 0.2.0 and keeps your settings.
2. Open Swype. Android requires one permission you have to grant yourself: **Accessibility → Swype Controller → On → Allow**. Swype comes back by itself. On Android 13+, if the switch is greyed out, the app links you to *Allow restricted settings*.
3. Ask your bot to connect Swype. It sends you a link like `swype://pair?t=…&b=Draven`. Tap it. Swype pairs, turns remote control on, and remembers the bot's name.
4. Android shows one more dialog by itself, *Stay reachable* (battery optimization). Tap **Allow**, or skip it.

After that there's nothing to set up. The main screen just shows that it's connected.

**What Android still makes you tap:** the accessibility switch (step 2), the battery dialog (optional), and, only if you turn on the wake word, the microphone and notification permission dialogs. Swype can't grant these for you, and it doesn't try to.

## For the bot: MCP

```
python3 tools/swype.py mcp            # MCP server on stdio (needs python3 + cryptography; websockets optional)
```

Register it with your agent as a stdio MCP server, for example `claude mcp add swype -- python3 /path/to/swype/tools/swype.py mcp`, or the equivalent in your agent's settings.

| Tool | What it does |
|---|---|
| `swype_pair_link` | Makes a one-time link to send to the user. Pairing finishes in the background. |
| `swype_watch` | Starts (or renews) the live session and returns the current screen. |
| `swype_screen` | The screen as last pushed by the phone. Instant while watching. |
| `swype_act` | One action or `{actions:[…]}`: `tap {index\|label\|x,y}`, `long_press`, `type {text, index\|label, submit}`, `scroll {direction}`, `back`, `home`, `open {app}`, `enter`, `wait {ms}`. Returns the new screen. |
| `swype_wait_event` | Waits for pushed events: `screen` (full or delta, with `typing`), `confirm`, `answer`, `task`, `wake`, `bye`. |
| `swype_set_wake_name` | Changes the name the phone listens for. It never turns the microphone on. |
| `swype_run_task`, `swype_task_status`, `swype_stop_task`, `swype_observe`, `swype_ping`, `swype_unwatch` | As before. |

The CLI uses the same session: `swype.py session` keeps one open, and `swype.py act open WhatsApp`, `act tap 3`, `act type "hola" --into 7`, `screen` and `events --wait 10` go through it.

### How it connects

- **Relay (always).** Both sides connect outward to a free ntfy relay (`https://ntfy.sh` by default). The phone needs no open port. One stream stays open, and posts reuse one kept-alive connection.
- **Direct link (when possible).** If `cloudflared` is installed on the computer, the session opens a free Cloudflare quick tunnel and offers it to the phone. The phone dials out to it over WebSocket, which avoids per-message setup and the relay's daily limit. If the tunnel can't be reached, everything stays on the relay.
- **Encryption.** Every message on either path is gzip + AES-256-GCM sealed with the pair-code key. Forged, tampered, replayed and stale commands are dropped.
- **Pair link.** The link carries a one-time token. The phone and the bot do an ECDH (P-256) exchange over the relay, sealed with the token, and both derive the pair code from it. The link is useless after one use or after 10 minutes. The manual fallback is still under *Advanced*: *Share a code instead*, then `swype.py pair`.
- **Lease.** Watching is a lease of up to 10 minutes that the bot renews. When it ends, the phone stops pushing. Turning remote control off ends everything at once.

### Limits of the free relay

ntfy.sh allows about 250 messages a day per IP address. Over the relay, the phone spaces pushed screen events at least 1.2 s apart, merges changes in between, and stops pushing after 170 events a day. Questions and answers still work after that. The computer renews the lease every 4 minutes. The direct link has none of these limits. You can also point both sides at your own ntfy server (*Advanced → Relay*, `--relay`).

## Wake word

- It's off by default. Turn it on with the switch on the main screen. Android asks for microphone and notification permission.
- It listens for the **name of the bot this phone is paired with**. The bot sends its name when it connects, and can change it with `swype_set_wake_name`. You can override the name in *Advanced → Wake name*. If no bot has given a name and you haven't set one, it won't start.
- Recognition runs on the phone with [Vosk](https://alphacephei.com/vosk/) (Apache 2.0) and its small offline English model, which is downloaded at build time and bundled in the APK. No audio leaves the phone, and nothing is paid.
- When the name is in the model's dictionary ("draven" is), the recognizer listens only for the name. Other names fall back to an approximate sound-alike match, which is less reliable, and the app says "approximate".
- While it listens, you see a persistent notification with **Stop**, plus Android's green mic dot.
- When it hears the name, it opens your bot's chat app (the Grok Bot app by default) and tells a watching bot. It can open the app, but it can't jump into a specific chat or start a voice call inside it.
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
- 0.3.0 has not been installed on a real phone yet. The live session was tested against the real Kotlin networking code acting as a phone, through a local relay and through ntfy.sh. The screens were rendered, not photographed.
- The direct link needs `cloudflared` and a network that allows Cloudflare tunnels. Where that's blocked, the relay limits above apply.
- Some phones (Samsung, Xiaomi) may still pause background apps. If your bot can't connect, open Swype once.
- Demo mode only understands explicit commands. A chosen model uses that provider's API on your own key.
- Inter font: SIL Open Font License 1.1. Vosk and its model: Apache 2.0.
