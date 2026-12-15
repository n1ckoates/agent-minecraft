# mcpreview

Render Minecraft Java assets, saved builds and post effects as PNGs from the terminal. Use it while iterating on art, camera angles and lighting. It works offline after setup, without a running client, account session, plugin or server.

World and item views are approximations. Post effects run through the release client's shader code on a hidden GPU surface. Use [agent-minecraft](https://github.com/n1ckoates/agent-minecraft) for live scenes, players, animation timing, player input and final in-game checks.

## Setup

Tested on Apple Silicon macOS with the JDK specified in [minecraft.properties](minecraft.properties). Use a licensed copy of Minecraft and follow the applicable game terms. An empty Minecraft installation needs about 120 MB of client code and libraries. Gradle caches its dependencies separately. The GPU commands need a graphical desktop and a supported Vulkan or OpenGL device.

```sh
./gradlew test installDist
./mcpreview block 'oak_stairs[facing=south]' build/steps.png
./mcpreview --version
./mcpreview --help
```

The launcher builds on first use. Rerun `./gradlew test installDist` after editing the source. To make the command available from any directory, link the launcher into a directory on PATH.

```sh
mkdir -p ~/.local/bin
ln -s "$PWD/mcpreview" ~/.local/bin/mcpreview
```

The [skill](skills/mcpreview/SKILL.md) is separate. To enable it in an individual project, run the relevant links there.

```sh
skill="$HOME/Developer/mcpreview/skills/mcpreview"
mkdir -p .agents/skills .claude/skills
ln -s "$skill" .agents/skills/mcpreview
ln -s "$skill" .claude/skills/mcpreview
```

## Shared Minecraft files

The installer uses the Minecraft Launcher's directory by default. On macOS this is `~/Library/Application Support/minecraft`, on Linux `~/.minecraft`. Set `MINECRAFT_HOME` to an absolute directory to use a custom installation or a disposable test cache. Use the same directory for both tools. On Windows the default is `%APPDATA%\.minecraft`.

The installer checks each file against the pinned release. It reuses `versions/<id>/<id>.jar`, `versions/<id>/<id>.json` and Maven paths under `libraries/`. There is no need for the launcher's external asset index, Fabric or a game session. The CLI requests a fresh install check when the cache selection changes or a classpath file is missing or newer than the build. Use `./gradlew installDist` to explicitly recheck all hashes.

Missing files are copied from matching old checkout downloads when available, otherwise downloaded. Each file is verified before publication. Concurrent installs can share a directory on a filesystem supporting hard links. An existing file is never replaced. A different revision of the version JSON is left in place and the pinned copy goes under `.runtime/metadata/`. For other conflicts the installer reports the path. Use a separate `MINECRAFT_HOME` if you want to keep a modified installation. No launcher accounts, profiles, worlds or settings are needed.

## Updating Minecraft

This checkout targets one stable release at a time. `mcpreview --version` reports the tool version and its pinned requirements. Ordinary builds and launches use those pins. Run the updater separately when moving to the latest stable release.

```sh
./gradlew updateMinecraft
git diff -- minecraft.properties
# Switch to the listed JDK if it changed.
./gradlew test installDist
./gradlew smokeTest
```

The updater checks Mojang's release metadata before changing the file. The installer selects exactly the libraries for that release. The build regenerates default block states when the pins change.

The manual smoke test generates a pack, a structure and an Anvil save in `build/smoke/`. It exercises the installed CLI, including broken inputs, item views, saved displays, camera batches and real post effects on Vulkan and OpenGL. It needs both GPU backends. Inspect `build/smoke/contact-sheet.png` for visual changes the numeric checks might miss. This task replaces its output directory on each run and stays outside `test` and `build`.

## Commands

Every successful render writes a PNG and prints a JSON object with the absolute output path and dimensions. Errors exit nonzero. Read stderr for warnings about approximations. Commands resolve paths from the calling directory and replace existing output files. Keep outputs outside your pack and world.

IDs default to `minecraft:`. Use `--pack DIR_OR_ZIP` to layer one resource pack over vanilla. Point to the directory or archive containing `pack.mcmeta` at its root. Examples using `demo:` assume matching assets in your pack.

### Build and block previews

```sh
mcpreview world ./world build/porch.png 10 64 10 180 -5 --feet --time day
mcpreview world cottage.nbt build/roof.png 10 6 11 135 23 --time day --size 960x540
mcpreview block 'spruce_door[open=true]' build/door.png --yaw 120 --pitch 10
printf '0\t0\t0\tminecraft:lantern\t15\n' > build/lamp.tsv
mcpreview world build/lamp.tsv build/lamp.png 0.5 1 2 180 20
```

World coordinates are X Y Z followed by Minecraft yaw and pitch in degrees. Yaw 0 faces +Z, 90 faces −X, 180 faces −Z. Positive pitch looks down. Coordinates place the eye. `--feet` adds 1.62 to Y. Use a stopped save or copy for a consistent snapshot.

| Source | Coordinates |
|---|---|
| World folder, dimension folder, region folder or individual `r.X.Z.mca` | Absolute world coordinates. World roots select the overworld. Reads modern Java Anvil sections and palettes read-only. |
| Vanilla structure `.nbt` or Sponge `.schem` v2/v3 | Local coordinates from (0,0,0). Uses the first structure palette and ignores schematic paste offsets. |
| Tab-separated text | One block per line with integer X, Y, Z, block state and optional light 0–15. No header. Blank lines and lines starting with # are skipped. |

World defaults are night, 800×500, 70° vertical FOV, brightness 0.5 and three samples per axis. Adjust with `--time day|night`, `--size WxH`, `--fov`, `--brightness 0..1`, `--samples 1..8` or `--fullbright`. Increase `--distance` if part of the build is clipped. The default is 48 blocks for Anvil and 160 for exports. A block preview frames one state in daylight. Omitted properties inherit the game's default state.

The CPU renderer bakes block models and textures and estimates lighting. Saved worlds and structure NBT include block displays, item displays, paintings and item frames. Supply the pack for custom models. Lighting and item poses are approximate. TSV and schematic inputs supply blocks only. Living entities, armour stands, text displays, framed map contents, sign text, banner patterns, weather and particles are omitted. Biome colours use a plains approximation. Some blocks rendered specially by the game use placeholders. Animated textures show a static frame. Expect warnings for unsupported geometry.

### Multiple cameras

```sh
mkdir -p build
cat >build/views.json <<'EOF'
[
  {"name":"door","position":[10.5,64,10.5],"yaw":180,"pitch":-5},
  {"name":"inside","position":[10.5,64,10.5],"yaw":0,"pitch":8,"fullbright":true},
  {"name":"roof","position":[8,76,14],"yaw":145,"pitch":25,"feet":false,"time":"day"}
]
EOF
mcpreview world ./world --views build/views.json --out build/views --feet --contact-sheet
```

Use 1–256 named cameras. Names must be unique ignoring case, start with a letter or digit and contain only ASCII letters, digits, dots, underscores and hyphens. The maximum is 64 characters. The name `contact-sheet` is reserved. Per-view overrides include `feet`, `size`, `fov`, `samples`, `time`, `brightness`, `fullbright`, `distance`, `effects` and `ticks`. Use `"effects":null` to disable an inherited effect chain.

Nearby views share source reads. The batch bakes block states once and reuses the same scene for different angles where possible. Each view with post effects runs its own GPU worker. Expect one PNG per name and optionally a labelled `contact-sheet.png`. The JSON includes `reads`, `states`, `views` and `failed`. A failed view gives a nonzero exit while successful views remain usable. Check the current JSON before opening a file from an older batch.

### Inspecting a save

```sh
mcpreview inspect ./world 10 65 -3
mcpreview slice ./world --y 65 --center 10,-3 --radius 24 --out build/plan.png
```

- `inspect` returns the block, properties, stored light and biome when available, plus block entity data. `status` distinguishes a saved block, air and an absent position. Check `reason` for absent data and `defaulted` for properties supplied by the game's defaults. Light may be stale in a stopped save.
- `slice` draws blocks at Y with north at the top. Air reveals surfaces up to `--depth` blocks down (default 8, maximum 64). Deeper surfaces are darker. Hatching indicates missing data. Thin vertical shapes and entities may be absent from a floor plan.
- Limit the area with `--center X,Z --radius R` or inclusive `--from X,Z --to X,Z`. Automatic bounds can include distant builds. Use `--scale 1..64` for pixels per block. `--pack` applies resource pack textures. The JSON includes the bounds and common states.

### Items, models and textures

```sh
mcpreview item apple build/apple.png --view gui
mcpreview item demo:camera build/held.png --pack pack --view firstperson --cooldown 0.5
mcpreview item demo:mask build/worn.png --pack pack --view head
mcpreview model minecraft:block/bookshelf build/shelf.png --yaw 220
mcpreview texture block/diamond_ore build/pixels.png --scale 16
mcpreview texture strip.png build/frame.png --frame 2 --scale 8
```

`item` evaluates an `items/<path>.json` definition. `model` opens `models/<path>.json` directly. Views are `turntable` (default), `firstperson`, `thirdperson`, `gui` and `head`. Yaw and pitch apply to rotating views. `--flag` sets custom model data flag 0. Cooldown runs from 1 just fired to 0 ready.

Poses are static, first person is right-handed, head view shows the item model only, and raw models are untinted. Some special client-rendered items and dynamic properties are unsupported. `texture` reads a texture ID or local PNG. Scaling uses nearest neighbour. `--frame` selects a zero-based square from a vertical strip, ignoring animation metadata.

### Pack checks and effects

```sh
mcpreview check --pack pack
mcpreview check --pack pack.zip --backend opengl
mcpreview world scene.tsv build/lens.png 0 64 10 180 0 --feet --pack pack --effects demo:grade,demo:finder
mcpreview effect demo:flash before.png build/flash.png --pack pack --ticks 0,2,5,10
mcpreview effect demo:print before.png build/print.png --pack pack --switch after.png --at 2 --ticks 0,4,8,12,24,40
```

- `check` parses metadata, items, models, blockstates, sounds and texture animation metadata. It resolves parent models and texture aliases, checks sound file and event references, tests animation frame bounds and compiles post effects. Inspect `check.warnings` for unresolved vanilla sounds and unused models. Built-in sound files outside the client JAR, font resources, every possible item predicate and block property legality need separate verification. Item previews also warn on missing textures.
- `world` and `block` provide per-pixel colour and depth to `--effects`. A flat input PNG has constant depth (default 4 metres, override with `--depth`). A switched image must have the same dimensions.
- Effects run in the supplied order. One tick produces a full-size frame. A comma-separated list produces a labelled sheet of up to 24 frames at increasing ticks from 0 to 1200. Default tick is 10. `--start` sets initial game time, default 100. The runner advances two frames per tick, including intermediate frames, to retain shader history.
- Vulkan is the default. Use `--backend opengl` for a second check. The worker runs in a separate JVM with a hidden rendering surface and a three-minute timeout. Simulated uniforms and scene inputs cannot reproduce every live render target or player state.

## Implementation

Java ports of the block baker, ray tracer, item preview and shader lab developed for [Everyone But You](https://github.com/n1ckoates/everyone-but-you/tree/5cf9836/tools). Runtime provisioning is adapted from [agent-minecraft](https://github.com/n1ckoates/agent-minecraft/tree/b3ba65b). Neither checkout is required. The build reads Minecraft's registry once to cache default block properties. Game files, project assets, saves and generated previews stay local and out of Git.
