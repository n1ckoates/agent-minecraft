# Live client checks

Clients render with their windows hidden by default. Add `--headed` at launch when the user wants to watch. The `--foreground` flag controls process lifetime independently. Snapshots report `windowHidden` and `windowFocused`.

## Prepare

1. Identify an observable claim and the smallest action that should establish it. Keep ordinary unit tests separate.
2. Use a trusted, disposable, loopback-only offline server supplied by the project. Read the project's instructions first. Launch it separately if needed. Never change authentication on a live server. The client automatically accepts the test server's resource packs.
3. Run `agent-minecraft sessions`. Pick a fresh session name and a unique player name per client. Use the same session prefix on every command. Do not take over someone else's running session.

## Drive one player

Run this in a persistent command session. The launcher prints JSON when ready and stays alive until close.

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

- `connect` waits for player control. Plugins may still be loading. Wait for a project signal such as `wait item example:camera`, `wait effect example:finder` or `wait event chat Welcome` started before the trigger. For a server pack also use `wait pack`. Recover using `reconnect`, or `disconnect` before switching servers.
- `slot 1` selects the first hotbar slot. `use` right-clicks, `attack` left-clicks, and `command 'example start'` sends a slash command with the player's permissions. Confirm the outcome separately. Acknowledgement only means the client attempted the action.
- To catch a short effect, use `batch "use" "wait ticks 15" "wait frame" "screenshot build/shot.png"`. Tune the delay for the effect. Separate CLI calls cannot guarantee tick spacing. For a server-driven event, start a wait on each client before triggering it.
- Inspect PNGs with an image viewer. For multiplayer, compare snapshots from different sessions and check entity profiles and equipment. A tracked entity can be behind a wall. The `visible` field checks line of sight and invisibility, ignoring camera direction.
- A failed wait or absent field deserves a snapshot, screenshot and session log check. Check `entitiesOmitted` before claiming an entity never arrived. Report the actions taken, specific observations, and what remains unverified.

## Inspect and interact

- Discover blocks with `scan chest --radius 8` or `scan --from -4,60,2 --to 4,68,10`. Runs are `[x,y,z,lengthAlongX,paletteIndex]`. Scans skip layers outside build height. Index -1 and `unknown` only refer to unloaded chunks. Loaded blocks may be behind walls or out of reach.

- Read `camera`, `crosshair`, `tabList.entries`, `inventory`, `packs`, `screenText`, `container` and `book` from `snapshot`. Use `jq` to select fields. Check `inFrustum` and projected `screen` coordinates, then verify pixels.
- Use `block X Y Z` for the loaded state. Try `wait block 10 64 2 minecraft:stone`, `wait position 10 65 2 --radius 1`, `wait entity minecraft:mannequin` or `wait effect demo:flash --gone`. Use `wait grounded` or `wait stationary` after movement and `wait frame` before a screenshot that must show the latest state. Aim using `look-at entity ID` or `look-at X Y Z`. Allow a frame or two before clicking.
- Use `press inventory`, `wait screen InventoryScreen`, `mouse click left X Y`, `type TEXT` and `press Escape` for in-game GUIs. Read GUI coordinates from `screenText.widgets`, or add `--px` for screenshot coordinates. Use `keydown tab` for sustained inputs.
- Use one event stream per session. Inspect `dropped` for gaps. Sound events are playback requests, including on muted clients. Entity and effect changes are sampled each tick. The cursor resets on relaunch.

```sh
cursor=$(agent-minecraft --session scout snapshot | jq -r .cursor)
agent-minecraft --session scout batch "use" "wait event chat Success"
agent-minecraft --session scout events --since "$cursor" | jq '.events[] | select(.type=="sound")'
```

Event waits only match events after the request or batch began. Put the trigger and wait in one batch, or save a cursor first and use `wait event chat Success --since "$cursor"` or `wait event sound demo:shutter --since "$cursor"`. Other types match any event, e.g. `wait event entity_add`. Successful waits return `tick`, `cursor` and the matched `event` or fact, not a snapshot. Add `--timeout MS` to fail sooner than 60 seconds.

## Adjust the client

Use `options` to list client options with their values and limits, and `options NAME VALUE` to change one through the game. It is faster and more reliable than clicking through menus. Drive the options screens with `press` and `mouse` only when the menus themselves are under test.

```sh
agent-minecraft --session scout options | jq -c '.options.fov'
agent-minecraft --session scout batch --bail "options resolution 1280x720" "options hideGui true" "options perspective third_person_front" "wait ticks 2" "screenshot build/front.png"
```

- Each change returns `value` and `previous`. Restore earlier values when the check is done if the session will be reused.
- Changes apply instantly, but the next frame renders later. Wait a couple of ticks before a screenshot. `language` waits for its resource reload and `resolution` for the resized window.
- `resolution` is the framebuffer size used by screenshots and recordings. High-density displays round to whole window points. Set it before `record start`, because it cannot change during a recording.
- Game options and `language` are saved in the session's `options.txt` and survive relaunching the same session. `hideGui`, `perspective` and `resolution` reset on launch. A server can still cap render distance.

## Time actions and capture video

Send short scripts as a single in-client batch. Each step returns JSON with its client tick. Instant actions share a tick, so insert waits for movement, aim updates and rendering. A batch stops at the first failure. Add `--continue` to run the remaining steps. Check individual results and exit status. Action acknowledgements include the event `cursor`.

```sh
agent-minecraft --session scout record start build/jump.mp4 --contact-sheet
agent-minecraft --session scout batch \
  "keydown forward" "wait ticks 4" "keydown jump" "wait ticks 3" \
  "screenshot build/jump.png" "snapshot" "keyup jump" "keyup forward"
agent-minecraft --session scout record stop
```

- Keep `record` and lifecycle commands outside batches. For generated sequences pipe JSON, e.g. `echo '[["use"],["wait","ticks",15],["snapshot"]]' | agent-minecraft --session scout batch`. Limit batches to 256 steps and two minutes.
- Standalone `keydown` persists across calls. A batch releases keys it newly held. Inspect `heldKeys` or call `keyup all` if needed.
- Recording needs FFmpeg. Use MP4 or WebM and optionally `--fps 1` through `--fps 60` (default 30). Keep window dimensions fixed. Recordings are silent. Compare `capturedFrames` with `frames` to detect repeated frames. Inspect the timestamped contact sheet first, then check the clip for fast events.

## Finish

Always run `record stop` if you started recording, even when a batch fails. Run `agent-minecraft --session scout close` for every client you launched, even after failures. Collect foreground command exits. Stop only the disposable server you started. Keep game data, screenshots and logs local unless sharing is authorized.

The installer shares verified Minecraft files with the official launcher. For experiments or conflicts, set `MINECRAFT_HOME` to an absolute scratch directory. Leave personal launcher files alone.
