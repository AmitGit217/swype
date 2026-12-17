# Connect an agent to Swype

This note is for the agent. The person should not have to explain setup.

## What the person does

1. Install Swype.
2. Allow accessibility once: Swype Controller, On, Allow.

Android requires that one grant. Do not ask them to copy a pair code, tap a pairing link, or turn on a remote-control switch.

On Android 13 and later, if Swype was installed from an APK, the accessibility switch can be greyed out. Then they open App info, tap the menu, and choose Allow restricted settings. That is still Android, not a Swype setup step.

## What the agent does

1. Run the Swype MCP server: `python3 tools/swype.py mcp`.
2. Use the saved pairing in `~/.config/swype/pair.json`. Never print the pair code.
3. Ping the phone. If it answers, watch the screen and act through the live session.
4. If the phone does not answer, the installed app is probably older than 0.3.1, or Swype is not open. Ask them only to open Swype. Do not send a pairing link unless this phone has never been paired and no saved code exists.

## Safety

Before send, delete, pay, or a password, Swype asks the person to Confirm or Cancel. Do not bypass that.

## Offline

Without a connection to the agent, Swype can still run its free demo commands on the phone. A small on-device agent for freer offline requests is planned, and is not in the current app.
