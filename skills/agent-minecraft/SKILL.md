---
name: agent-minecraft
description: Launch and control real Minecraft Java Edition 26.4 clients for manual development checks. Use for playtesting a local server or Paper plugin, inspecting per-player visibility, checking a server resource pack or shader, verifying a multiplayer flow, or capturing actual in-game screenshots.
---

# Agent Minecraft

Use the installed `agent-minecraft` command from the project being tested. Run `agent-minecraft --help` for the full command set. If missing, try `~/Developer/agent-minecraft/agent-minecraft` or resolve the skill's symlink and go up two directories to the checkout. See its README for setup. The tool needs JDK 25 and a graphical desktop. Expect a visible game window per session.

## Prepare

1. Identify an observable claim and the smallest action that should establish it. Keep ordinary unit tests separate.
2. Use a trusted, disposable, loopback-only offline server supplied by the project. Read the project's instructions first. Launch it separately if needed. Never change authentication on a live server, accept a EULA for someone, or use personal credentials. The client automatically accepts the test server's resource packs.
3. Pick a fresh session name and a unique player name per client. Use the same session prefix on every command. Do not take over someone else's running session.

## Drive one player

Run this in a persistent command session. In Codex, use a short yield and keep the returned command session open. The launcher prints JSON when ready and stays alive until close.

```sh
agent-minecraft --session scout launch --foreground --player Scout
```

In separate calls, substitute the test port and the inputs appropriate for the scenario.

```sh
agent-minecraft --session scout wait menu
agent-minecraft --session scout connect 127.0.0.1:25565
agent-minecraft --session scout snapshot
agent-minecraft --session scout look 180 8
agent-minecraft --session scout move forward 6
agent-minecraft --session scout screenshot build/scout.png
```

- `connect` waits for player control. Plugins may still be loading. Wait for a project signal such as `wait item example:camera`, `wait effect example:finder` or `wait chat 'Welcome'`. Chat includes old lines. Use a fresh session or compare before and after.
- `slot 1` selects the first hotbar slot. `use` right-clicks, `attack` left-clicks, and `command 'example start'` sends a slash command with the player's permissions. Confirm the outcome separately. Acknowledgement only means the client attempted the action.
- To catch a short effect, schedule the frame inside the game with `use --capture build/shot.png --ticks 15`. Tune the delay for the effect. A new CLI process costs several ticks. For a server-driven event, start a wait on each client before triggering it.
- Inspect PNGs with an image viewer. For multiplayer, compare snapshots from different sessions and check entity profiles and equipment. A tracked entity can be behind a wall. The `visible` field checks line of sight and invisibility, ignoring camera direction. A shader can still show a frozen image after the entity disappears.
- A failed wait or absent field deserves a snapshot, screenshot and session log check. Check `entitiesOmitted` before claiming an entity never arrived. Report the actions taken, specific observations, and what remains unverified.

## Finish

Run `agent-minecraft --session scout close` for every client you launched, even after failures. Collect foreground command exits. Stop only the disposable server you started. Keep game data, screenshots and logs local unless sharing is authorized.
