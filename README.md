# agent-minecraft

Control real Minecraft Java Edition clients and render offline previews from one CLI. Preview a build or check a pack while iterating. Then connect a hidden client to verify the exact player experience. Both modes target **Minecraft 26.4** and require **Java 25** on PATH.

```sh
agent-minecraft --version
agent-minecraft preview block 'oak_stairs[facing=south]' build/steps.png
agent-minecraft preview check --pack pack
agent-minecraft --session scout launch --foreground --player Scout
```

- [Offline previews](docs/preview.md) render blocks, worlds, items and textures, inspect saves, and run post effects through Minecraft’s shader code. No client or server starts.
- [Live sessions](#first-session) run the official client with Fabric Loader and a client-only control mod. The project supplies the server. No server plugin is required.
- [Agent skill](skills/agent-minecraft/SKILL.md) covers both workflows. [Releases](docs/releases.md) explains versioning and publishing.

## Installation

The combined distribution starts at 0.2.0. Until that release is published, use the source build below. Use a licensed copy of Minecraft and follow the applicable game terms.

```sh
# Once released, run on demand or install globally.
npx agent-minecraft@latest --version
npm install -g agent-minecraft@latest
```

Use the same install command to update, or replace `latest` with an exact version for a repeatable setup. Keep npm optional dependencies enabled. The launcher selects a matching binary without running an install script. Each native binary contains the control mod and the offline renderer. No Go, Gradle or source checkout is needed.

Standalone binaries for macOS (Apple Silicon and Intel) and Linux x64 are also built for [GitHub Releases](https://github.com/n1ckoates/agent-minecraft/releases). Verify the download against `SHA256SUMS`, rename it to `agent-minecraft`, mark it executable and put it on PATH. macOS Apple Silicon is the primary tested platform. The client and GPU effects need a graphical desktop. Recording additionally requires FFmpeg.

## Build from source

Use Go 1.24 or newer and JDK 25. Node 24 and npm are needed only for packaging and its tests.

```sh
./gradlew test installDist
./agent-minecraft --version
./agent-minecraft --help
```

For a global CLI, link the repository launcher from a directory on PATH.

```sh
mkdir -p ~/.local/bin
ln -s "$PWD/agent-minecraft" ~/.local/bin/agent-minecraft
```

The [agent skill](skills/agent-minecraft/SKILL.md) can be linked independently in each project. For a global npm installation, use `skill="$(npm root -g)/agent-minecraft/skills/agent-minecraft"` instead of the first line below. Run the relevant commands from the consuming project, adjusting the checkout path as needed.

```sh
skill="$HOME/Developer/agent-minecraft/skills/agent-minecraft"
mkdir -p .agents/skills .claude/skills
ln -s "$skill" .agents/skills/agent-minecraft
ln -s "$skill" .claude/skills/agent-minecraft
```

Open a new agent session and ask it to use the agent-minecraft skill. The links follow changes in this checkout. After changing the Go CLI, preview module or Java mod, rerun `./gradlew test installDist` and relaunch clients.

## Shared Minecraft files

The installer uses the Minecraft Launcher's directory by default. On macOS this is `~/Library/Application Support/minecraft`, on Linux `~/.minecraft`. Set `MINECRAFT_HOME` to an absolute directory to use a custom installation or a disposable test cache. Both modes use this cache. An empty cache needs about 120 MB for previews and about 600 MB total for live clients.

The installer checks each file against the pinned release. It reuses `versions/<id>/<id>.jar`, `versions/<id>/<id>.json` and Maven paths under `libraries/`. Fabric JARs also live in `libraries/`. The game reads `assets/indexes/` and `assets/objects/` directly. Private tool files live under `~/.agent-minecraft` by default. Set `AGENT_MINECRAFT_HOME` to an absolute directory to isolate them. This includes the renderer, Fabric profile, extracted natives, optional FFmpeg and sessions. Each launch rechecks shared files and uses a separate game directory under `.sessions/`.

Missing files are downloaded as needed. Each file is verified before publication. Concurrent installs can share a directory on a filesystem supporting hard links. An existing file is never replaced. A different revision of the version JSON is left in place and the pinned copy goes under `.runtime/metadata/`. If an asset index ID has been reused, the game gets a private index under `.runtime/asset-views/` linked to the shared objects. For other conflicts the installer reports the path. Use a separate `MINECRAFT_HOME` if you want to keep a modified installation. No launcher accounts, profiles, worlds or settings are needed.

## Updating Minecraft

This checkout targets one stable release at a time. `agent-minecraft --version` reports the tool version and its pinned requirements. Ordinary builds and launches use those pins. Run the updater separately when moving to the latest stable release.

```sh
./gradlew updateMinecraft
git diff -- package.json
git status --short .changeset
# Switch to the listed JDK if it changed.
./gradlew test installDist
./gradlew :smokeTest :preview:smokeTest
```

The updater checks Mojang's release metadata and a compatible stable Fabric Loader before changing the file. Rebuild and relaunch clients after a change. Startup checks the private Minecraft members used by snapshots before opening the control socket. If a member moved, the error identifies each affected feature and the client log.

A change to the Minecraft release also creates a major change file. The preview smoke test generates disposable fixtures and checks Vulkan and OpenGL. Inspect `preview/build/smoke/contact-sheet.png`. The live smoke test opens a hidden client, checks the title screen, events, diagnostics, screenshots and video, then closes it. It needs a graphical session and FFmpeg with libx264. Reports and captures go in `build/smoke/<session>/`.

For multiplayer checks, start a disposable offline-mode server bound to loopback separately. Run `./gradlew :smokeTest -Pserver=127.0.0.1:25587` with its port. Use a spawn with room to move and a nearby entity. The client accepts server packs, sends `/list` to elicit chat, checks TAB, movement, inventory and targeting, records in-world footage and reconnects. An item in the inventory and a server pack give the most coverage. Review warnings and skipped checks in `report.json`. Neither smoke path runs during `test` or `build`.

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
| `preview --help` | Show [offline rendering and inspection commands](docs/preview.md). |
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

## Internals and limits

- The native Go CLI resolves downloads, launches a JVM per game session, handles files and speaks newline-delimited JSON over the local socket. Subsequent commands reuse that JVM. A Fabric mixin dispatches commands on the Minecraft tick thread through a Unix socket in a private session directory. Commands within one session run serially. The client disables pointer capture so background sessions can coexist.
- Session files and logs live in `~/.agent-minecraft/.sessions/NAME/` by default. Check `client.log` on startup or connection failures. If the socket path is too long, choose a shorter `AGENT_MINECRAFT_HOME`.
- `./gradlew test` runs unit tests without launching Minecraft. `./gradlew installDist` also compiles the mod against the downloaded game. Live checks are manual and need a display. Keep project-specific scenarios in their own repositories.
- This tool targets a local desktop. Windows hosts, authenticated multiplayer, singleplayer creation, navigation and a public SDK are outside this release.

## License

[MIT](LICENSE) covers the tool. Minecraft and its dependencies remain subject to their own terms and are downloaded separately.
