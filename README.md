# agent-minecraft

Control real Minecraft Java Edition clients from a terminal. Inspect the player's view of a multiplayer game, exercise interactions, and save the game's rendered frames. Designed for agents running manual checks during development.

Each session runs the official **26.4** client with Fabric Loader **0.20.1** and a small client-only control mod. The server belongs to the project under test. No server plugin is required.

## Setup

Tested on Apple Silicon macOS with JDK 25 and a graphical desktop. Use a licensed copy of Minecraft and follow the applicable game terms. The initial build downloads about 600 MB of game files into this checkout. Gradle caches its own dependencies separately.

```sh
./gradlew test installDist
./agent-minecraft --help
```

To make the CLI and [agent skill](skills/agent-minecraft/SKILL.md) available to other projects, run the following from the checkout with `~/.local/bin` on PATH. Skip the final line for a client you don't use. Existing installations should be checked before linking.

```sh
mkdir -p ~/.local/bin ~/.codex/skills ~/.claude/skills
ln -s "$PWD/agent-minecraft" ~/.local/bin/agent-minecraft
ln -s "$PWD/skills/agent-minecraft" ~/.codex/skills/agent-minecraft
ln -s "$PWD/skills/agent-minecraft" ~/.claude/skills/agent-minecraft
```

Open a new agent session and ask it to use the agent-minecraft skill. The links follow changes in this checkout. After changing Java or mod code, rerun `./gradlew test installDist` and relaunch clients.

## First session

Keep this command running in one terminal or persistent agent tool call. A real game window opens. The launcher prints a snapshot once the title screen is ready.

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

For multiple players, give each a different session and player name. Sessions have separate game directories, options and logs. Reusing a session reuses those files. The default session is `default` and the default player is `AgentMC`. Omitting `--foreground` returns once the title screen is ready. Some agent hosts terminate descendants when a command exits, so prefer foreground mode in agent sessions.

## Commands

Prefix each command with `agent-minecraft [--session NAME]`. Commands emit one JSON object on stdout, except help. Failures exit nonzero and report an error on stderr. Paths resolve from the caller's directory. Screenshot files at the requested path are replaced.

| Command | Behavior |
| --- | --- |
| `install` | Fetch and cache the client, libraries, loader and assets. The repository launcher also bootstraps on first use. |
| `launch [--foreground] [--player NAME]` | Open an isolated, muted, windowed client with Moody brightness. |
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
| `move DIRECTION N` | Hold forward, back, left, right or jump for 1–400 ticks. Momentum can carry the player farther. |
| `use`, `attack` | Invoke one normal right- or left-click action. Confirm outcomes through state or pixels. |
| `use --capture PATH.png --ticks N` | Right-click and request a framebuffer capture 1–400 client ticks later in the same invocation. |
| `screenshot PATH.png` | Capture the real game framebuffer with HUD and post effects. |
| `close` | Quit the session and wait for the client process to exit. |

## Reading results

The client exposes up to 24 tracked entities within 64 blocks, prioritizing living entities. Check `entitiesOmitted` for truncation. The `visible` flag combines line of sight with the player's invisibility rules. It ignores the camera's field of view. Inspect screenshots for framing, actual materials, occlusion and shader behavior. Chat strings are trimmed to 256 characters. Some HUD fields use reflection against this pinned client and may go missing on upgrade.

Server events and rendering advance independently. A pack may equip an item after the player joins. An effect can begin before its actors spawn or preserve an earlier frame after the actors disappear. Wait for the relevant item, effect or chat, then verify what happened. A tick is normally about 50 ms. Capture requests read the last rendered frame, which can lag under load.

## Internals and limits

- The CLI starts a separate JVM. A Fabric mixin dispatches commands on the Minecraft tick thread through a Unix socket in a private session directory. Commands within one session run serially. The client disables pointer capture so background sessions can coexist.
- Session files and logs live in `.sessions/NAME/`. Check `client.log` on startup or connection failures. Keep checkout paths short enough for Unix sockets. Game files live in `.runtime/`. Remove its `.verified` marker to recheck hashes after suspected cache corruption.
- `./gradlew test` runs unit tests without launching Minecraft. `./gradlew installDist` also compiles the mod against the downloaded game. Live checks are manual and need a display. Keep project-specific scenarios in their own repositories.
- v1 targets a local desktop. Windows hosts, authenticated multiplayer, singleplayer creation, GUI automation, navigation and a public SDK are outside this release. A server integration and offline asset previews are separate future work.
