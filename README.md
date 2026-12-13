# agent-minecraft

Control real Minecraft Java Edition clients from a terminal. Inspect the player's view of a multiplayer game, exercise interactions, and save the game's rendered frames. Designed for agents running manual checks during development.

Each session runs the official **26.4** client with Fabric Loader **0.20.1** and a small client-only control mod. The server belongs to the project under test. No server plugin is required.

## Setup

Tested on Apple Silicon macOS with JDK 25 and a graphical desktop. Use a licensed copy of Minecraft and follow the applicable game terms. The initial build downloads about 600 MB of game files into this checkout. Gradle caches its own dependencies separately.

```sh
./gradlew test installDist
./agent-minecraft --help
```

For a global CLI, link the repository launcher from a directory on PATH.

```sh
mkdir -p ~/.local/bin
ln -s "$PWD/agent-minecraft" ~/.local/bin/agent-minecraft
```

The [agent skill](skills/agent-minecraft/SKILL.md) can be linked independently in each project. Run the relevant commands from the consuming project, adjusting the checkout path as needed.

```sh
skill="$HOME/Developer/agent-minecraft/skills/agent-minecraft"
mkdir -p .agents/skills .claude/skills
ln -s "$skill" .agents/skills/agent-minecraft
ln -s "$skill" .claude/skills/agent-minecraft
```

Open a new agent session and ask it to use the agent-minecraft skill. The links follow changes in this checkout. After changing Java or mod code, rerun `./gradlew test installDist` and relaunch clients.

## First session

Keep this command running in one terminal or persistent agent tool call. The game runs with its window hidden by default. The launcher prints a snapshot once the title screen is ready.

```sh
agent-minecraft --session scout launch --foreground --player Scout
```

Run these from another terminal. The first three work without a server.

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

The CLI accepts only localhost or 127.0.0.1 and always connects over IPv4 loopback. Use a **trusted offline-mode development server bound to loopback**. This client uses the game's offline developer mode and automatically accepts server-supplied resource packs. Packs can download from external URLs. The tool never reads launcher accounts or manages a server. Leave production authentication and worlds alone.

Add `--headed` to watch the session in a visible window. The independent `--foreground` flag keeps the launcher running and works in either mode. Hidden sessions still use a graphical desktop and a GPU. The client leaves its SDL window hidden while Minecraft renders normally to the framebuffer. Check `windowHidden` and `windowFocused` in a snapshot to verify the actual window state.

For multiple players, give each a different session and player name. Sessions have separate game directories, options and logs. Reusing a session reuses those files. The default session is `default` and the default player is `AgentMC`. Omitting `--foreground` returns once the title screen is ready. Some agent hosts terminate descendants when a command exits, so prefer foreground mode in agent sessions.

## Commands

Prefix each command with `agent-minecraft [--session NAME]`. Commands emit JSON on stdout, except help. Failures exit nonzero. Check stderr and individual batch results. Paths resolve from the caller's directory. Screenshot files at the requested path are replaced.

| Command | Behavior |
| --- | --- |
| `install` | Fetch and cache the client, libraries, loader and assets. The repository launcher also bootstraps on first use. |
| `launch [--foreground] [--headed] [--player NAME]` | Start an isolated, muted client with Moody brightness. Use `--headed` to show it. |
| `connect localhost[:PORT]` | Join from the title screen and wait for player control. Default port 25565. Close and relaunch to switch servers. |
| `snapshot` | Read the current client state, including GUI, world, player, hotbar, equipment, nearby entities, effects, title, action bar and chat. |
| `wait menu`, `wait ready` | Wait for the title screen or active play without a blocking overlay. |
| `wait item ID`, `wait effect ID` | Match a hotbar item or model ID, or a post effect in the last frame. |
| `wait world ID`, `wait screen CLASS` | Match the dimension ID or a screen's simple class name. |
| `wait chat TEXT` | Find a case-sensitive substring in the last 20 messages. Old lines can match. |
| `wait ticks N` | Wait 1–400 client ticks. State waits poll for up to 60 seconds and return the matching snapshot. |
| `command 'example start'` | Send a server command. A leading slash is optional. Normal permission checks apply. |
| `look YAW PITCH` | Set absolute angles in degrees. Yaw 0 faces south, 180 north, positive pitch looks down. |
| `slot N` | Select hotbar slot 1–9. Empty slots are omitted from snapshots. |
| `batch [--bail] "step" ...` | Execute a sequence in the game. Accepts JSON on stdin when steps are omitted. |
| `keydown KEY`, `keyup KEY` | Hold or release forward, back, left, right, jump, sprint, sneak, use or attack. Use `keyup all` to release all held controls. |
| `move DIRECTION N` | Hold forward, back, left, right or jump for 1–400 ticks. Momentum can carry the player farther. |
| `use`, `attack` | Invoke one normal right- or left-click action. Confirm outcomes through state or pixels. |
| `use --capture PATH.png --ticks N` | Right-click and request a framebuffer capture 1–400 client ticks later in the same invocation. |
| `screenshot PATH.png` | Capture the real game framebuffer with HUD and post effects. |
| `record start FILE [--fps N] [--contact-sheet]` | Begin background video capture to an MP4 or WebM. |
| `record stop` | Finalize the current session's video and optional PNG summary. |
| `close` | Quit the session and wait for the client process to exit. |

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
  agent-minecraft --session scout batch --json --bail
```

- The CLI sends a whole batch to the game in one request. Consecutive instantaneous actions share a client tick. Use `wait ticks`, a state condition, or a timed action to advance. After changing aim or selecting an item, allow a tick for the game to update targeting. Wait for the server's response when necessary.
- Batchable commands are `keydown`, `keyup`, `move`, `slot`, `look`, `use`, `attack`, `command`, `wait`, `snapshot` and `screenshot`. Use JSON arrays for complex arguments. Each session processes one request at a time. Keep recording start and stop outside the batch.
- Standalone keys stay down across CLI calls. Batches release newly held keys on completion. In-game errors and loss of player control release held inputs. Check `snapshot.heldKeys` or call `keyup all` to reset. Pressing and releasing a movement key in the same tick gives the game no time to move.
- Each result carries its client tick. Batches always return an ordered JSON array, including when `--json` is omitted. Syntax errors can reject the whole request. Runtime errors appear in the array and cause a nonzero exit. By default later steps still run. `--bail` stops on the first synchronous execution failure. PNG encoding finishes asynchronously, so a late file error cannot cancel actions already issued.
- Limit each batch to 256 steps and two minutes. Each state wait has a 60-second limit. At most four screenshot reads may be outstanding. Use recording for dense sequences.

## Recording

```sh
agent-minecraft --session scout record start build/demo.mp4 --fps 30 --contact-sheet
agent-minecraft --session scout batch "move forward 20" "look 90 0" "wait ticks 15"
agent-minecraft --session scout record stop
```

Use a working FFmpeg with libx264 for MP4 or libvpx for WebM. The tool checks the absolute path in `AGENT_MINECRAFT_FFMPEG`, then the checkout's `.runtime/bin/ffmpeg`, then PATH. Set the override before launching the client and keep it set for subsequent commands. Only recording needs FFmpeg.

The client captures the game framebuffer including HUD and shaders. Recording is silent, defaults to 30 fps and accepts 1–60 fps. Leave the window size fixed. Stop before closing. The completed video replaces the requested path at stop. `frames` counts output frames, `capturedFrames` counts actual game samples. Under load the encoder repeats frames to preserve elapsed time. A higher output rate cannot restore missing motion.

With `--contact-sheet`, stop also produces `build/demo-contact.png` in this example. The sheet samples up to eight times per second and picks up to 18 timestamped thumbnails based on visual changes. Inspect the clip or request a timed screenshot for events shorter than the sampling interval.

## Reading results

The client exposes up to 24 tracked entities within 64 blocks, prioritizing living entities. Check `entitiesOmitted` for truncation. The `visible` flag combines line of sight with the player's invisibility rules. It ignores the camera's field of view. Inspect screenshots for framing, actual materials, occlusion and shader behavior. Chat strings are trimmed to 256 characters. Some HUD fields use reflection against this pinned client and may go missing on upgrade.

Server events and rendering advance independently. A pack may equip an item after the player joins. An effect can begin before its actors spawn or preserve an earlier frame after the actors disappear. Wait for the relevant item, effect or chat, then verify what happened. A tick is normally about 50 ms. Capture requests read the last rendered frame, which can lag under load.

## Internals and limits

- The CLI starts a separate JVM. A Fabric mixin dispatches commands on the Minecraft tick thread through a Unix socket in a private session directory. Commands within one session run serially. The client disables pointer capture so background sessions can coexist.
- Session files and logs live in `.sessions/NAME/`. Check `client.log` on startup or connection failures. Keep checkout paths short enough for Unix sockets. Game files live in `.runtime/`. Remove its `.verified` marker to recheck hashes after suspected cache corruption.
- `./gradlew test` runs unit tests without launching Minecraft. `./gradlew installDist` also compiles the mod against the downloaded game. Live checks are manual and need a display. Keep project-specific scenarios in their own repositories.
- v1 targets a local desktop. Windows hosts, authenticated multiplayer, singleplayer creation, GUI automation, navigation and a public SDK are outside this release. A server integration and offline asset previews are separate future work.
