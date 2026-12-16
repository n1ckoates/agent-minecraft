# Live sessions

Use a real Minecraft: Java Edition client to test a local server, inspect what each player sees and [record a session](#recording). Each player runs in a separate client. No server plugin is required.

## First session

Keep this command running in one terminal or persistent agent tool call. The game runs with its window hidden by default. The launcher prints a snapshot once the title screen is ready.

```sh
agent-minecraft --session scout launch --foreground --player Scout
```

Run these from another terminal. The first three work without a server. To play in a world, start a **trusted offline-mode development server bound to loopback**. The client automatically accepts server resource packs, which can download files from external URLs.

```sh
agent-minecraft --session scout wait menu
agent-minecraft --session scout snapshot
agent-minecraft --session scout screenshot build/menu.png

# Use your project's disposable server port.
agent-minecraft --session scout connect 127.0.0.1:25565
agent-minecraft --session scout look 180 8
agent-minecraft --session scout move forward 8
agent-minecraft --session scout screenshot build/world.png
agent-minecraft --session scout close
```

The CLI accepts only localhost or 127.0.0.1 and always connects over IPv4 loopback. It uses the game’s offline developer mode. The tool never reads launcher accounts or manages a server.

Add `--headed` to watch the session in a visible window. The independent `--foreground` flag keeps the launcher running and works in either mode. Hidden sessions still use a graphical desktop and a GPU. The client leaves its SDL window hidden while Minecraft renders normally to the framebuffer. Check `windowHidden` and `windowFocused` in a snapshot to verify the actual window state.

Omitting `--foreground` returns once the title screen is ready. Some agent hosts terminate child processes when a command exits, so prefer foreground mode in agent sessions.

## Multiple players

Give each player a different session and player name. This example uses `jq` to look up each player's entity ID, then turns them to face each other. Use a local test server where the two players spawn within sight of each other.

```sh
agent-minecraft --session scout launch --player Scout
agent-minecraft --session guide launch --player Guide
agent-minecraft --session scout connect 127.0.0.1:25565
agent-minecraft --session guide connect 127.0.0.1:25565

guide=$(agent-minecraft --session scout wait entity minecraft:player |
  jq -r '.nearbyEntities[] | select(.profile.name == "Guide") | .id')
scout=$(agent-minecraft --session guide wait entity minecraft:player |
  jq -r '.nearbyEntities[] | select(.profile.name == "Scout") | .id')
agent-minecraft --session scout look-at entity "$guide"
agent-minecraft --session guide look-at entity "$scout"

agent-minecraft --session scout wait ticks 5
agent-minecraft --session guide wait ticks 5
agent-minecraft --session scout screenshot scout.png
agent-minecraft --session guide screenshot guide.png
agent-minecraft --session scout close
agent-minecraft --session guide close
```

Each session has its own game directory, options and logs. Reusing a session reuses those files. The default session is `default` and the default player is `AgentMC`.

## Commands

Prefix each command with `agent-minecraft [--session NAME]`. Commands emit JSON on stdout, except help. Failures exit nonzero. Check stderr and individual batch results. Paths resolve from the caller's directory. Screenshot files at the requested path are replaced.

| Command | Behavior |
| --- | --- |
| `preview --help` | Show [build and asset preview commands](preview.md). |
| `install` | Fetch and cache the client, libraries, loader and assets. The repository launcher also bootstraps on first use. |
| `launch [--foreground] [--headed] [--player NAME]` | Start an isolated, muted client with Moody brightness. Use `--headed` to show it. |
| `sessions` | List running clients in the current tool home with names, PIDs and log paths. |
| `connect localhost[:PORT]` | Join from the title screen and wait for player control. Default port 25565. |
| `disconnect`, `reconnect` | Return to the title screen, or rejoin the last address in this client. Disconnect first to switch servers. |
| `snapshot` | Read the current client state, including GUI, world, player, hotbar, equipment, nearby entities, effects, title, action bar and chat. |
| `events [--since CURSOR]`, `events clear` | Read recent events or clear their history. |
| `block X Y Z` | Read the client block state at integer coordinates. Unloaded positions have a status and no block ID. |
| `wait menu`, `wait ready` | Wait for the title screen or active play without a blocking overlay. |
| `wait item ID`, `wait effect ID` | Match a hotbar item or model ID, or a post effect in the last frame. |
| `wait world ID`, `wait screen CLASS` | Match the dimension ID or a screen's simple class name. |
| `wait chat TEXT` | Find a case-sensitive substring in the last 20 messages. Old lines can match. Append `--new` or `--since CURSOR` for a fresh event. |
| `wait sound ID` | Match a sound request by exact ID. Supports the same freshness options. |
| `wait pack` | Wait for at least one server pack and all current server packs active with no loading overlay. |
| `wait entity TYPE` | Wait for a tracked entity other than the local player, e.g. `minecraft:mannequin`. Entity and effect waits accept `--gone`. |
| `wait block X Y Z ID` | Match a loaded block's exact ID. |
| `wait position X Y Z [--radius N]` | Wait until the player's feet are within N blocks (default 0.5). |
| `wait ticks N` | Wait 1–400 client ticks. State waits check each client tick for up to 60 seconds and return the matching snapshot. |
| `command 'example start'` | Send a server command. A leading slash is optional. Normal permission checks apply. |
| `look YAW PITCH` | Set absolute angles in degrees. Yaw 0 faces south, 180 north, positive pitch looks down. |
| `look-at X Y Z`, `look-at entity ID` | Aim at an exact point or the centre of an entity by network ID or UUID. For a block centre, add 0.5 to each coordinate. |
| `slot N` | Select hotbar slot 1–9. Empty slots are omitted from snapshots. |
| `batch [--bail] "step" ...` | Execute a sequence in the game. Accepts JSON on stdin when steps are omitted. |
| `keydown KEY`, `keyup KEY` | Hold or release a binding such as forward, back, jump, sprint, sneak, tab, use or attack. Use `keyup all` to release all held controls. |
| `move DIRECTION N` | Hold forward, back, left, right or jump for 1–400 ticks. Momentum can carry the player farther. |
| `use`, `attack` | Invoke one normal right- or left-click action. Confirm outcomes through state or pixels. |
| `press KEY`, `type TEXT` | Tap a binding or physical key such as `inventory`, `perspective`, `Escape` or `ctrl+a`. Type into a focused field. |
| `mouse move X Y`, `mouse click\|down\|up BUTTON [X Y]`, `mouse scroll AMOUNT` | Drive an in-game GUI. Use left, middle or right. Positive scroll goes up. Coordinates use GUI units by default, add `--px` for screenshot pixels. |
| `screenshot PATH.png` | Capture the real game framebuffer with HUD and post effects. |
| `record start FILE [--fps N] [--contact-sheet]` | Begin background video capture to an MP4 or WebM. |
| `record stop` | Finalize the current session's video and optional PNG summary. |
| `close` | Quit the session and wait for the client process to exit. |

## State and events

`snapshot` includes a `cursor` and client `tick`. Use the cursor to inspect everything that happened between two observations. The latest 2,048 events share one sequence per client process. `dropped` reports a gap, and clearing the history preserves the current cursor. Reacquire it after relaunching.

```sh
cursor=$(agent-minecraft --session scout snapshot | jq -r .cursor)
agent-minecraft --session scout use
agent-minecraft --session scout wait sound demo:shutter --since "$cursor"
agent-minecraft --session scout events --since "$cursor" |
  jq '.events[] | select(.type == "sound") | {tick, id, source, volume, pitch, position, result}'
```

- `--new` starts at the beginning of the request, including earlier steps of the same batch. Use `--since` when the trigger was in an earlier call. Fresh matches return `matchedEvent`. Plain chat waits read recent HUD lines. Plain sound waits search retained events.
- Events cover chat, sound requests, pack acknowledgements, world transitions, tracked entity appearances and removals, rendered effect changes, and explicit use and attack commands. Entity and effect changes are sampled once per client tick, so shorter changes can be missed. Muted clients still report sound requests with their engine result. Use human listening checks for audibility.
- `nearbyEntities` is sorted by distance and capped at 1,024. Check `entitiesOmitted`. `visible` combines line of sight and invisibility rules. `inFrustum` and normalised `screen` coordinates describe approximate framing. Only the framebuffer shows the final image. `camera` and `crosshair` can lag input until the next frame.
- `inventory` uses zero-based indices, `hotbar` uses one-based slots. `screenText.widgets` gives GUI bounds, including slot indices when exposed. `pointer` gives both GUI and pixel coordinates. `container`, `book`, `tabList` and `packs` expose client-side data. Some fields rely on reflection in the pinned version. Use `keydown tab` and leave time for rendering to photograph the player list.
- Inputs wait for active loading screens and pending accepted server packs. A plugin may still equip items or offer a pack later. Use explicit waits for game-specific signals. A disconnected screen exposes the server's reason in `screenText.disconnectReason`.

## Tick-timed batches

To take a screenshot in midair, keep forward held as jump begins. Use explicit waits where the game needs to advance.

```sh
agent-minecraft --session scout batch --bail \
  "keydown forward" "wait ticks 4" "keydown jump" \
  "wait ticks 3" "screenshot build/jump.png" "snapshot" \
  "keyup jump" "keyup forward"
```

Alternatively pipe an array of argument arrays. This captures the frame 15 ticks after a right-click and returns state from that same tick.

```sh
echo '[["use"],["wait","ticks",15],["screenshot","build/shot.png"],["snapshot"]]' |
  agent-minecraft --session scout batch --bail
```

- The CLI sends a whole batch to the game in one request. Consecutive instantaneous actions share a client tick. Use `wait ticks`, a state condition, or a timed action to advance. After changing aim or selecting an item, allow a tick for the game to update targeting. Wait for the server's response when necessary.
- All control and observation commands are batchable. Keep install, sessions, launch, connect, disconnect, reconnect and close outside the batch. Use JSON arrays for complex arguments. Each session processes one request at a time. Keep recording start and stop outside the batch.
- Standalone keys stay down across CLI calls. Batches release newly held keys on completion. In-game errors and loss of player control release held inputs. Check `snapshot.heldKeys` or call `keyup all` to reset. Pressing and releasing a movement key in the same tick gives the game no time to move.
- Each result carries its client tick. Batches return an ordered JSON array. Syntax errors can reject the whole request. Runtime errors appear in the array and cause a nonzero exit. By default later steps still run. `--bail` stops on the first synchronous execution failure. PNG encoding finishes asynchronously, so a late file error cannot cancel actions already issued.
- Limit each batch to 256 steps and two minutes. Each state wait has a 60-second limit. At most four screenshot reads may be outstanding. Use recording for dense sequences.

## Recording

```sh
agent-minecraft --session scout record start build/demo.mp4 --fps 30 --contact-sheet
agent-minecraft --session scout batch "move forward 20" "look 90 0" "wait ticks 15"
agent-minecraft --session scout record stop
```

Use a working FFmpeg with libx264 for MP4 or libvpx for WebM. The tool checks the absolute path in `AGENT_MINECRAFT_FFMPEG`, then the tool home's `.runtime/bin/ffmpeg`, then PATH. Set the override before launching the client and keep it set for subsequent commands. Only recording needs FFmpeg.

The client captures the game framebuffer including HUD and shaders. Recording is silent, defaults to 30 fps and accepts 1–60 fps. Leave the window size fixed. Stop before closing. The completed video replaces the requested path at stop. `frames` counts output frames, `capturedFrames` counts actual game samples. Under load the encoder repeats frames to preserve elapsed time. A higher output rate cannot restore missing motion.

With `--contact-sheet`, stop also produces `build/demo-contact.png` in this example. The sheet samples up to eight times per second and picks up to 18 timestamped thumbnails based on visual changes. Inspect the clip or request a timed screenshot for events shorter than the sampling interval.

## Reading results

Chat snapshots contain the last 20 messages trimmed to 256 characters. Use the event stream to distinguish repeated messages.

Server events and rendering advance independently. A pack may equip an item after the player joins. An effect can begin before its actors spawn or preserve an earlier frame after the actors disappear. Wait for the relevant item, effect or chat, then verify what happened. A tick is normally about 50 ms. Capture requests read the last rendered frame, which can lag under load.

## Troubleshooting

Session files and logs live in `~/.agent-minecraft/.sessions/NAME/` by default. Check `client.log` on startup or connection failures. If the socket path is too long, choose a shorter [`AGENT_MINECRAFT_HOME`](setup.md#shared-minecraft-files).

Live sessions require a local graphical desktop. Authenticated multiplayer, singleplayer world creation and automatic navigation are unsupported.
