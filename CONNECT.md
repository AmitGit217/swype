# Connect an agent to Swype

This note is for the agent (the AI the person talks to). The person shouldn't have to explain anything.

## What the person does

1. Install Swype.
2. Allow accessibility once: **Swype Controller → On → Allow**.

Android requires that one grant. Don't ask them for a pair code or a remote-control switch.
(On Android 13+, an APK install can grey out the switch. Then: *App info → ⋮ → Allow restricted settings*. That's an Android rule, not a Swype step.)

## What you do

1. Run the MCP server: `python3 tools/swype.py mcp`. It holds the live session open.
2. **Already paired** (`~/.config/swype/pair.json` exists): call `swype_ping`, then `swype_watch`. Never print the pair code.
3. **New phone:** the person taps *Send to your agent* in Swype and forwards you a note with a `swype://pair?…&from=phone` link. Call `swype_pair_join` with that link (or `python3 tools/swype.py pair-join "<link>"`) while Swype is open. Done.
   **Or one scan / one tap (any AI: Claude, ChatGPT, Grok, Cursor...):** call `swype_pair_link` (optional `bot`, `png_path`). It returns `link`, `qr_png` (a QR image of the link), and `qr_text` (the same QR as text). Show the QR or send the link. The person scans it with the phone camera or taps it, then taps *Connect* once in Swype (it names you and asks, so a stray link can't take over the phone). Pairing finishes in the background (10 min, one use) and is saved to `pair.json`. If they copy the link on the phone instead, Swype picks it up from the clipboard.
   Without MCP: `python3 tools/swype.py pair-link --bot "<your name>" --qr --png /tmp/swype-qr.png` prints the link and a terminal QR, writes the PNG, then waits and saves. `swype.py qr "<text>" [--png PATH]` turns any text into a QR. No extra packages needed.
4. Put your own name in `pair.json` (`"bot": "<your name>"`) or set `SWYPE_BOT_NAME`. The phone learns it from every request. It becomes the wake name and the name of your small on-phone version ("Mini <your name>").

## Live view

- `swype_watch` starts the live session. The phone pushes screen changes, typing, Confirm/Cancel questions, task and job results. Read them with `swype_screen` (instant) and `swype_wait_event`.
- `swype_stream` starts a small local streaming server: a page plus a server-sent-event feed of the screen, on 127.0.0.1.

## The small version of you on the phone

- `swype_mini` shows its skills, jobs, and the tasks it kept for you.
- `swype_mini_teach` teaches it a skill: a name, phrases, and plain steps such as `open WhatsApp, tap "Mamá"`.
- `swype_mini_handoff` gives it a job (now, `in_seconds`, `at`, or `repeat_minutes`). It runs offline on the phone.
- When the person asks it something it can't do alone, it keeps the task for you. That pushes a `for_bot` event. Take tasks with `swype_mini_claim`.

## Safety

Before send, delete, pay or a password, Swype asks the person **Confirm / Cancel** on the phone. Don't bypass that.
