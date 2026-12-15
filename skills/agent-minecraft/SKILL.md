---
name: agent-minecraft
description: Launch and control real Minecraft Java Edition clients for manual development checks. Use for playtesting a local server or Paper plugin, inspecting per-player visibility, checking a server resource pack or shader, verifying a multiplayer flow, capturing screenshots or video, or reproducing timed input sequences.
---

# Agent Minecraft

Use the installed `agent-minecraft` command from the project being tested. Check `agent-minecraft --version` against the project’s Minecraft version. Run `agent-minecraft --help` for the full command set. If missing, try `~/Developer/agent-minecraft/agent-minecraft` or resolve the skill's symlink and go up two directories to the checkout. See its README for setup. Building needs Go 1.24+. The game needs the JDK in `minecraft.properties` and a graphical desktop. Clients render with their windows hidden by default. Add `--headed` at launch when the user wants to watch. The `--foreground` flag controls process lifetime independently. Snapshots report `windowHidden` and `windowFocused`.

## Prepare

1. Identify an observable claim and the smallest action that should establish it. Keep ordinary unit tests separate.
2. Use a trusted, disposable, loopback-only offline server supplied by the project. Read the project's instructions first. Launch it separately if needed. Never change authentication on a live server, accept a EULA for someone, or use personal credentials. The client automatically accepts the test server's resource packs.
3. Run `agent-minecraft sessions`. Pick a fresh session name and a unique player name per client. Use the same session prefix on every command. Do not take over someone else's running session.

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

- `connect` waits for player control. Plugins may still be loading. Wait for a project signal such as `wait item example:camera`, `wait effect example:finder` or `wait chat 'Welcome'`. For a server pack also use `wait pack`. Recover using `reconnect`, or `disconnect` before switching servers.
- `slot 1` selects the first hotbar slot. `use` right-clicks, `attack` left-clicks, and `command 'example start'` sends a slash command with the player's permissions. Confirm the outcome separately. Acknowledgement only means the client attempted the action.
- To catch a short effect, use `batch --bail "use" "wait ticks 15" "screenshot build/shot.png"`. Tune the delay for the effect. Separate CLI calls cannot guarantee tick spacing. For a server-driven event, start a wait on each client before triggering it.
- Inspect PNGs with an image viewer. For multiplayer, compare snapshots from different sessions and check entity profiles and equipment. A tracked entity can be behind a wall. The `visible` field checks line of sight and invisibility, ignoring camera direction. A shader can still show a frozen image after the entity disappears.
- A failed wait or absent field deserves a snapshot, screenshot and session log check. Check `entitiesOmitted` before claiming an entity never arrived. Report the actions taken, specific observations, and what remains unverified.

## Inspect and interact

- Read `camera`, `crosshair`, `tabList.entries`, `inventory`, `packs`, `screenText`, `container` and `book` from `snapshot`. Use `jq` to select fields. Check `inFrustum` and projected `screen` coordinates, then verify pixels.
- Use `block X Y Z` for the loaded state. Try `wait block 10 64 2 minecraft:stone`, `wait position 10 65 2 --radius 1`, `wait entity minecraft:mannequin` or `wait effect demo:flash --gone`. Aim using `look-at entity ID` or `look-at X Y Z`. Allow a frame or two before clicking.
- Use `press inventory`, `wait screen InventoryScreen`, `mouse click left X Y`, `type TEXT` and `press Escape` for in-game GUIs. Read GUI coordinates from `screenText.widgets`, or add `--px` for screenshot coordinates. Use `keydown tab` for sustained inputs.
- Use one event stream per session. Inspect `dropped` for gaps. Sound events are playback requests, including on muted clients. Entity and effect changes are sampled each tick. The cursor resets on relaunch.

```sh
cursor=$(agent-minecraft --session scout snapshot | jq -r .cursor)
agent-minecraft --session scout batch --bail "use" "wait chat Success --new"
agent-minecraft --session scout events --since "$cursor" | jq '.events[] | select(.type=="sound")'
```

Plain chat waits can match old lines. `--new` starts at the beginning of this request or batch. To check after a separate trigger use `wait chat Success --since "$cursor"` or `wait sound demo:shutter --since "$cursor"`.

## Time actions and capture video

Send short scripts as a single in-client batch. Each step returns JSON with its client tick. Instant actions share a tick, so insert waits for movement, aim updates and rendering. Use `--bail` to stop on the first synchronous failure. Check individual results and exit status.

```sh
agent-minecraft --session scout record start build/jump.mp4 --contact-sheet
agent-minecraft --session scout batch --bail \
  "keydown forward" "wait ticks 4" "keydown jump" "wait ticks 3" \
  "screenshot build/jump.png" "snapshot" "keyup jump" "keyup forward"
agent-minecraft --session scout record stop
```

- Keep `record` and lifecycle commands outside batches. For generated sequences pipe JSON, e.g. `echo '[["use"],["wait","ticks",15],["snapshot"]]' | agent-minecraft --session scout batch --bail`. Limit batches to 256 steps and two minutes.
- Standalone `keydown` persists across calls. A batch releases keys it newly held. Inspect `heldKeys` or call `keyup all` if needed.
- Recording needs FFmpeg. Use MP4 or WebM and optionally `--fps 1` through `--fps 60` (default 30). Keep window dimensions fixed. Recordings are silent. Compare `capturedFrames` with `frames` to detect repeated frames. Inspect the timestamped contact sheet first, then check the clip for fast events.

## Finish

Always run `record stop` if you started recording, even when a batch fails. Run `agent-minecraft --session scout close` for every client you launched, even after failures. Collect foreground command exits. Stop only the disposable server you started. Keep game data, screenshots and logs local unless sharing is authorized.

The installer shares verified Minecraft files with the official launcher. For experiments or conflicts, set `MINECRAFT_HOME` to an absolute scratch directory. Leave personal launcher files alone.

If the target release differs, check the consuming project’s requirements before updating the tool. Follow the tool’s README for release upgrades and manual smoke checks.
