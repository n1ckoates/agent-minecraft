# agent-minecraft

A command-line tool that lets coding agents control real Minecraft clients and render builds and assets. Like [`agent-browser`](https://agent-browser.dev/) but for Minecraft.

![agent-minecraft walks up to a cherry sapling, uses bone meal to grow it, steps back and saves a screenshot of the tree.](.github/assets/demo.gif)

- **[Live sessions](#first-session)** — Move a player, inspect the world, take screenshots and record video in Minecraft: Java Edition.
- **[Multiplayer](#multiplayer)** — Control multiple players on a local server and compare what each one sees.
- **[Build and asset previews](#build-and-asset-previews)** — Render worlds, structures, blocks, items and textures as PNGs without launching the game.
- **[Resource packs](#resource-packs)** — Find missing assets and test post-processing shaders with Minecraft’s own code.

## Installation

```sh
npm install -g agent-minecraft
```

`agent-minecraft` currently targets Minecraft: Java Edition 26.4.1. On first use, it downloads Minecraft if it isn't already installed.

The CLI supports macOS and Linux. Install Java 25 for live clients, reading Minecraft saves and structures, pack validation and GPU effects.

Before upgrading, close the default session with `agent-minecraft close` and each named session with `agent-minecraft --session NAME close`. Relaunch them after upgrading.

## Quick start

Render the cherry sapling from the demo without starting a client or server:

```sh
agent-minecraft preview block cherry_sapling sapling.png
```

Open `sapling.png` to see the result.

## For coding agents

Install the [agent skill](skills/agent-minecraft/SKILL.md) in your project.

```sh
npx skills add n1ckoates/agent-minecraft
```

Start a new agent session and try this prompt:

> Join my local test server as two players. Have them face each other, then take a screenshot from each player’s perspective.

## First session

Start a local, offline-mode Minecraft server first. No server plugin or mod is required.

Walk forward for 20 ticks, inspect the player’s surroundings and capture the view:

```sh
agent-minecraft launch
agent-minecraft connect 127.0.0.1:25565
agent-minecraft move forward 20
agent-minecraft snapshot
agent-minecraft screenshot world.png
agent-minecraft close
```

`snapshot` returns compact JSON with the player’s status, inventory, nearby entities and crosshair target. Refs such as `@e1` name what you can inspect. Open `world.png` to see the player’s view.

Live sessions require a graphical desktop. The window is hidden by default. Use `agent-minecraft launch --headed` to watch.

<details>
<summary>Live commands</summary>

Run `agent-minecraft [--session NAME] COMMAND`. Use `launch --foreground` in a persistent terminal if your agent closes background processes. Send commands from a second terminal.

| Command                                                                       | Behavior                                                                                                                                          |
| ----------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------- |
| `preview --help`                                                              | Show [build and asset preview commands](#build-and-asset-previews).                                                                               |
| `install`                                                                     | Download missing Minecraft files ahead of time.                                                                                                   |
| `launch [--foreground] [--headed] [--player NAME]`                            | Start a muted client. Use `--headed` to show the window.                                                                                          |
| `sessions`                                                                    | List running clients and their logs.                                                                                                              |
| `connect localhost[:PORT]`                                                    | Join from the title screen and wait for player control. Default port 25565.                                                                       |
| `disconnect`, `reconnect`                                                     | Return to the title screen, or rejoin the last address in this client. Disconnect first to switch servers.                                        |
| `snapshot`                                                                    | Read compact client state: player, inventory, screen, entities, target, HUD and packs. Refs name entities, blocks, widgets and slots.             |
| `events [--since CURSOR]`, `events clear`                                     | Read recent chat, sound, entity, world and pack events, or clear their history.                                                                   |
| `inspect @REF`, `inspect X Y Z`                                               | Show details behind a ref, such as an item tooltip, or a client block by position. Unloaded blocks have a status and no ID.                       |
| `wait menu`, `wait ready`                                                     | Wait for the title screen or active play without a blocking overlay.                                                                              |
| `wait item ID`, `wait effect ID`                                              | Match a hotbar item or model ID, or a post effect in the last frame.                                                                              |
| `wait world ID`, `wait screen CLASS`                                          | Match the dimension ID or a screen's simple class name.                                                                                           |
| `wait event chat TEXT`                                                        | Match case-sensitive chat text after the request or batch began, or after `--since CURSOR`.                                                       |
| `wait event sound ID`, `wait event TYPE`                                      | Match a sound request by exact ID, or any event of another type such as `entity_add`.                                                             |
| `wait pack`                                                                   | Wait for at least one server pack and all current server packs active with no loading overlay.                                                    |
| `wait entity TYPE`                                                            | Wait for a tracked entity other than the local player, e.g. `minecraft:mannequin`. ID waits accept `--gone`.                                      |
| `wait block X Y Z ID`                                                         | Match a loaded block's exact ID.                                                                                                                  |
| `wait position X Y Z [--radius N]`                                            | Wait until the player's feet are within N blocks (default 0.5).                                                                                   |
| `wait frame`, `wait grounded`, `wait stationary`                              | Wait for the next rendered frame, the player on the ground, or the player still for a tick.                                                       |
| `wait ticks N`                                                                | Wait 1–400 client ticks. Other waits poll each tick for 60 seconds or `--timeout MS`, and return the match, not a snapshot.                       |
| `command 'example start'`                                                     | Send a server command. A leading slash is optional. Normal permission checks apply.                                                               |
| `look YAW PITCH`                                                              | Set absolute angles in degrees. Yaw 0 faces south, 180 north, positive pitch looks down.                                                          |
| `look-at X Y Z`, `look-at @REF`                                               | Aim at a point, an entity or a block. Use a ref from this session.                                                                               |
| `wait crosshair @REF`                                                         | Wait for a fresh rendered frame with the specified block or entity under the crosshair.                                                          |
| `slot N`, `slot @sN`                                                          | Select hotbar slot 1–9. The corresponding refs are `@s1` to `@s9`.                                                                               |
| `batch [--continue] "step" ...`                                               | Execute a sequence in the game, stopping at the first failure. Accepts JSON on stdin when steps are omitted.                                      |
| `keydown KEY`, `keyup KEY`                                                    | Hold or release a binding such as forward, back, jump, sprint, sneak, tab, use or attack. Use `keyup all` to release all held controls.           |
| `move DIRECTION N`                                                            | Hold forward, back, left, right or jump for 1–400 ticks. Momentum can carry the player farther.                                                   |
| `use [@REF]`, `attack [@REF]`                                                 | Right- or left-click once. With a ref, aim first and check reach and the crosshair before acting. Verify the outcome separately.                 |
| `press KEY`, `type TEXT`                                                      | Tap a binding or physical key such as `inventory`, `perspective`, `Escape` or `ctrl+a`. Type into a focused field.                                |
| `mouse move X Y`, `mouse click\|down\|up BUTTON [X Y]`, `mouse scroll AMOUNT` | Drive an in-game GUI. Use left, middle or right. Positive scroll goes up. Coordinates use GUI units by default, add `--px` for screenshot pixels. |
| `options`, `options NAME VALUE`                                               | List client options and limits, or change one, e.g. `options fov 90`. See [Change client options](#change-client-options).                        |
| `hover @REF`, `click @REF [--right] [--shift]`                                | Point at or click the centre of a visible widget or slot. Use `click @s42 --shift` to quick-move a stack.                                        |
| `fill @REF TEXT`                                                              | Focus an editable field and replace its contents. Use an empty string to clear it.                                                               |
| `screenshot PATH.png [--annotate]`                                            | Save the framebuffer. Add ref labels for widgets and slots, or visible entities and the targeted block. Returns pixel centres in `annotations`.  |
| `record start FILE [--fps N] [--contact-sheet]`                               | Begin background video capture to an MP4 or WebM.                                                                                                 |
| `record stop`                                                                 | Finalize the current session's video and optional PNG summary.                                                                                    |
| `close`                                                                       | Quit the session and wait for the client process to exit.                                                                                         |

</details>

<details>
<summary>Wait for events and time actions</summary>

Wait for another player to appear, then capture a jump in midair:

```sh
agent-minecraft wait entity minecraft:player
agent-minecraft batch "keydown forward" "wait ticks 4" "keydown jump" "wait ticks 3" "screenshot jump.png"
```

A batch runs commands in order, stops at the first failure and returns a JSON array. Add `--continue` to run every step. Actions acknowledge with `ok`, `tick` and the event `cursor`. Instant actions can share a tick. Use `wait ticks` to give the client time to update. The batch releases any keys it pressed when it finishes.

To find changes between snapshots, save the event cursor before the action.

```sh
cursor=$(agent-minecraft snapshot | jq -r .cursor)
agent-minecraft use
agent-minecraft events --since "$cursor"
```

The client keeps the last 2,048 events. Check `dropped` for gaps. For entities, `visible` checks line of sight and invisibility, while `inFrustum` checks camera framing. Use a screenshot to confirm what actually appeared.

</details>

<details>
<summary>Change client options</summary>

`agent-minecraft options` lists each option with its value and limits. `options NAME VALUE` changes one and reports the new and previous values. Use `jq` to read one, e.g. `agent-minecraft options | jq .options.fov`.

```sh
agent-minecraft batch "options hideGui true" "options perspective third_person_front" "options fov 50" "wait frame" "screenshot front.png"
```

| Option                                                                                                                                                                         | Values                                                                                                                         |
| ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ | ------------------------------------------------------------------------------------------------------------------------------ |
| `fov`, `gamma`, `guiScale`, `renderDistance`, `maxFps`, `biomeBlendRadius`                                                                                                     | Numbers within the listed `min` and `max`. `guiScale 0` is automatic. `maxFps` moves in steps of 10 and 260 is unlimited.      |
| `chatScale`, `chatOpacity`, `textBackgroundOpacity`, `fovEffectScale`, `screenEffectScale`, `darknessEffectScale`, `damageTiltStrength`                                        | 0 to 1.                                                                                                                        |
| `graphicsPreset`, `clouds`, `particles`, `chatVisibility`, `attackIndicator`, `mainHand`, `perspective`                                                                        | One of the listed `values`.                                                                                                    |
| `ambientOcclusion`, `entityShadows`, `vignette`, `bobView`, `hideLightningFlashes`, `forceUnicodeFont`, `showSubtitles`, `autoJump`, `toggleCrouch`, `toggleSprint`, `hideGui` | `true` or `false`.                                                                                                             |
| `language`                                                                                                                                                                     | A language code such as `fr_fr`. The step waits for the resource reload.                                                       |
| `resolution`                                                                                                                                                                   | Framebuffer size such as `1280x720`, which screenshots and recordings use. High-density displays round to whole window points. |

Options change through the game's own settings, so they apply as if chosen in the options screens. Invalid values fail without changing anything. A server can still limit the effective render distance. Let a frame render with `wait frame` before a screenshot.

The client saves changed game options and language to `options.txt` in the session's game directory, so they carry over when the same session relaunches. `hideGui`, `perspective` and `resolution` reset on launch. `resolution` cannot change during a recording.

</details>

<details>
<summary>Record a video</summary>

With FFmpeg installed and a player connected, record a silent video and a contact sheet of key frames:

```sh
agent-minecraft record start demo.mp4 --fps 30 --contact-sheet
agent-minecraft move forward 20
agent-minecraft look 90 0
agent-minecraft record stop
```

Stop recording before closing the client. Use FFmpeg with libx264 for MP4 or libvpx for WebM. Set `AGENT_MINECRAFT_FFMPEG` to the binary’s absolute path before launch if it isn’t on PATH.

</details>

### Scan a region

```sh
agent-minecraft scan chest --radius 8
agent-minecraft scan --from -4,60,2 --to 4,68,10
```

A radius of 1–32 reads a cube around the block containing the player's feet. Explicit corners are inclusive. Scans skip layers outside the dimension’s build height. `from` and `to` give the scanned bounds, or `null` if the entire region is above or below the world.

Scans read the client's loaded blocks, even behind walls. Give a block ID to limit the output to its states. Scans never request missing chunks.

Each row in `runs` is `[x,y,z,length,paletteIndex]`. Starting at that position, move along +X for `length` blocks with the same state in `palette`. Index `-1` marks positions in unloaded chunks. With an ID filter, unknown positions count toward `unknown` but have no runs. Check `unknown` before concluding an area is empty. `matched` counts individual known blocks included in the result. The 274,625-position limit applies to requested bounds across all steps before clipping. Narrow the region or supply an ID if a single scan exceeds 16,384 runs.

## Multiplayer

Give each player a unique session and player name. Both clients can join the same local server, with independent controls, inventories and camera views.

<details>
<summary>Compare two players’ perspectives</summary>

This example uses `jq` to find each player’s entity ref. Start with a local server where the two players spawn within sight of each other.

```sh
agent-minecraft --session scout launch --player Scout
agent-minecraft --session guide launch --player Guide
agent-minecraft --session scout connect 127.0.0.1:25565
agent-minecraft --session guide connect 127.0.0.1:25565

guide=$(agent-minecraft --session scout wait entity minecraft:player |
  jq -r '.entity | select(.name == "Guide") | .ref')
scout=$(agent-minecraft --session guide wait entity minecraft:player |
  jq -r '.entity | select(.name == "Scout") | .ref')
agent-minecraft --session scout look-at "$guide"
agent-minecraft --session guide look-at "$scout"

agent-minecraft --session scout wait ticks 5
agent-minecraft --session guide wait ticks 5
agent-minecraft --session scout screenshot scout.png
agent-minecraft --session guide screenshot guide.png
agent-minecraft --session scout close
agent-minecraft --session guide close
```

</details>

## Build and asset previews

Render a saved world, structure or asset without launching Minecraft:

```sh
agent-minecraft preview world cottage.nbt roof.png 10 6 11 135 23 --time day
agent-minecraft preview item apple apple.png --view gui
agent-minecraft preview texture block/diamond_ore ore.png --scale 16
```

Each render writes a PNG and prints its path and dimensions as JSON. Lighting and item poses are approximate. Use a [live session](#first-session) to verify the final appearance.

Blocks, items, models, textures and TSV worlds render without Java. TSV inspection and floor plans also run natively. The CLI reads vanilla resources from the verified client JAR. Directory and ZIP packs use strict JSON and individual resource reads are limited to 64 MiB. Scaling a local PNG needs no Minecraft files at all, and a texture ID downloads only the Minecraft client JAR.

<details>
<summary>Camera positions and supported formats</summary>

The five numbers after the output path are the camera’s X, Y, Z, yaw and pitch. Yaw 0 faces south and 180 faces north. Positive pitch looks down. Use `--feet` to place the camera 1.62 blocks above the coordinates.

| Source                                                                  | Coordinates                                                                                                                                 |
| ----------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------- |
| World folder, dimension folder, region folder or individual `r.X.Z.mca` | Absolute world coordinates. World roots select the overworld. Reads modern Java Anvil sections and palettes read-only.                      |
| Vanilla structure `.nbt` or Sponge `.schem` v2/v3                       | Local coordinates from (0,0,0). Uses the first structure palette and ignores schematic paste offsets.                                       |
| Tab-separated text                                                      | One block per line with integer X, Y, Z, block state and optional light 0–15. No header. Blank lines and lines starting with # are skipped. |

Work from a stopped save or a copy. Saved worlds and structure NBT can include block and item displays, paintings and item frames. Schematics and TSV files supply blocks only. Living entities, weather and particles are omitted.

Use `--size 960x540` to set the image dimensions, `--time day` for daylight and `--distance` to include more distant blocks. Run `agent-minecraft preview --help` for all options.

</details>

<details>
<summary>Render multiple views of a build</summary>

```sh
mkdir -p build
cat >build/views.json <<'EOF'
[
  {"name":"door","position":[10.5,64,10.5],"yaw":180,"pitch":-5},
  {"name":"inside","position":[10.5,64,10.5],"yaw":0,"pitch":8,"fullbright":true},
  {"name":"roof","position":[8,76,14],"yaw":145,"pitch":25,"feet":false,"time":"day"}
]
EOF
agent-minecraft preview world ./world --views build/views.json --out build/views --feet --contact-sheet
```

Provide up to 256 named views. Each camera produces a PNG, and `--contact-sheet` combines them in a labelled image. Check `failed` in the JSON output for any views that didn’t render.

</details>

<details>
<summary>Inspect a save and draw a floor plan</summary>

```sh
agent-minecraft preview inspect ./world 10 65 -3
agent-minecraft preview slice ./world --y 65 --center 10,-3 --radius 24 --out build/plan.png
```

`inspect` reads the saved block state, light, biome and block entity data. `slice` draws a top-down view with north at the top. Hatching marks missing data.

</details>

## Resource packs

Check a pack for missing models, textures and sounds, then preview an item with the pack applied. Use a directory or ZIP with `pack.mcmeta` at its root:

```sh
agent-minecraft preview check --pack ./pack
agent-minecraft preview item apple apple.png --pack ./pack --view firstperson
```

<details>
<summary>Test post-processing shaders</summary>

Pack checks require strict JSON and limit individual resources read for cross-file checks to 64 MiB. They compile post-processing shaders using Minecraft’s own code. GPU effects require a graphical desktop and Vulkan or OpenGL.

Replace `demo:flash` with an effect from your pack. Compare several ticks in one contact sheet or render a world with depth information:

```sh
agent-minecraft preview effect demo:flash before.png flash.png --pack ./pack --ticks 0,2,5,10
agent-minecraft preview world ./world view.png 0 64 10 180 0 --feet --pack ./pack --effects demo:flash
```

Use `--backend opengl` to switch from Vulkan to OpenGL. A PNG supplies a single depth value. Use `world` or `block` for per-pixel depth.

</details>

## License

[MIT](LICENSE)
