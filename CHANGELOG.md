# Changelog

All notable changes to agent-minecraft. Entries come from the files in `.changeset/` (see [docs/releases.md](docs/releases.md)). Each version targets one Minecraft Java Edition release, named in its GitHub release.

## 0.5.0

### Breaking Changes

#### Target Minecraft 26.4.1

Client control and offline previews now require Minecraft 26.4.1 and Java 25.

## 0.4.0

### Breaking Changes

#### Stop batches at the first failure

`batch` now stops at the first failed step by default. Add `--continue` to run the remaining steps. The `--bail` flag is gone.

#### Compact snapshots with refs and `inspect`

`snapshot` returns a smaller, reorganized JSON object. Each fact has one place. Sections are null when unavailable and optional fields are omitted at their defaults.

- `player` adds game mode, health, food, saturation, armor, XP, air, `grounded`, status effects and item cooldowns. `world` reports dimension, biome, weather and time of day. `hud` adds boss bars and the scoreboard sidebar alongside titles and the TAB list.
- Refs name things to act on: `@e` entities, `@b` the targeted block, `@w` screen widgets and `@s` slots. Refs last for the session and fail with `Stale ref` once their target is gone.
- `inventory` numbers player slots from one: `@s1`–`@s9` hotbar, `@s10`–`@s36` backpack, `@s37`–`@s40` armor and `@s41` offhand. Open screens list slots with their items and GUI bounds together.
- Chat history moved out of the snapshot. Read chat from `events`.
- `inspect @REF` shows details such as item tooltips, lore, durability, entity UUIDs, equipment and profiles, widget state and block state. `inspect X Y Z` replaces `block X Y Z`. `wait block` is unchanged.

Close running clients before upgrading. The client protocol version is now 3.

#### Return concise wait and action replies

Successful waits return `ok`, `tick`, `cursor` and the matched `event`, `entity`, `block`, `item`, `position` or `frame` instead of a full snapshot. Run `snapshot` afterwards, or in the same batch, for full state. Action acknowledgements and screenshots now include the event `cursor`.

#### Wait for fresh events of any type

`wait event chat TEXT`, `wait event sound ID` and `wait event TYPE` replace `wait chat` and `wait sound`. They only match events after the request or batch began, so old chat lines no longer satisfy a wait. Use `--since CURSOR` to start from a saved cursor. The `--new` flag is gone.

#### Aim and interact by ref

Replace `look-at entity ID` with `look-at @e1`. You can also aim at a block with `look-at @b1`, confirm the target with `wait crosshair @b1` and select a hotbar slot with `slot @s1`. Give `use` or `attack` a block or entity ref to aim, check reach and verify the crosshair before acting.

### Features

#### Label screenshots with refs

Use `screenshot view.png --annotate` to mark screen controls and slots, or visible entities and the targeted block. The reply includes each ref and its pixel coordinates. The labels appear only in the saved PNG.

#### Scan live regions

Use `scan [ID] --radius N` or explicit `--from` and `--to` corners to read loaded blocks, including those behind walls. Scans skip layers outside build height, group adjacent states and count only positions in unloaded chunks as `unknown`.

#### Change client options

`agent-minecraft options` lists client options with their values and limits. `options NAME VALUE` changes one through the game's own settings and reports the new and previous values. It works in batches, e.g. `batch "options hideGui true" "options perspective third_person_front" "wait ticks 2" "screenshot front.png"`.

Supported options include `fov`, `gamma`, `guiScale`, `renderDistance`, `maxFps`, `graphicsPreset`, `clouds`, `particles`, `language`, `hideGui`, `perspective` and `resolution`, plus HUD, accessibility and movement toggles. Invalid values fail without changing anything. Game options and language persist in the session's `options.txt`. `hideGui`, `perspective` and `resolution` reset on launch, and `resolution` cannot change during a recording.

#### Operate screen widgets and inventory slots by ref

Use `hover @s1`, `click @s42 --shift`, `click @w1` or `fill @w2 TEXT` with refs from the current screen. Clicks accept `--right` and `--shift`.

#### Watch live sessions in a local dashboard

Run `agent-minecraft dashboard start` to watch all local clients and inspect commands and results. Use `agent-minecraft dashboard stop` to close the viewer without closing any clients.

#### Wait for frames, landing and stillness

`wait frame` waits for the next rendered frame, `wait grounded` for the player to stand on the ground and `wait stationary` for the player to stay still for a tick. Every wait except `wait ticks` accepts `--timeout MS` up to 60000. Item, world, screen, entity, effect and block waits accept `--gone`.

## 0.3.0

### Breaking Changes

#### Restart live clients when upgrading

Before upgrading, run `agent-minecraft close` for the default session and `agent-minecraft --session NAME close` for each named session. Launch them again after upgrading.

The CLI and live client now exchange typed JSON requests. Older clients and CLIs cannot use the new protocol. Command syntax and batch input are unchanged. The client now validates arguments before checking game state, so the first error you see may change. Malformed requests receive an error reply.

### Features

#### Add a project homepage

The new homepage includes a copyable npm install command and links to guides for live sessions, build and asset previews, and the agent skill.

#### Render blocks, items, models and TSV worlds without Java

CPU previews, view batches and TSV inspection and floor plans now run directly in the CLI. Reading Minecraft saves, structures and schematics still uses Java 25, as do GPU effects and pack validation. Resource packs use strict JSON. Contact sheets and floor plans use built-in lettering for consistent output across platforms.

#### Preview textures without Java

`agent-minecraft preview texture` now runs natively. Scaling a local PNG or cropping an animation frame needs neither Java nor Minecraft files, and a texture ID downloads and verifies only the Minecraft client JAR instead of the full library classpath. Flat `preview effect` inputs, tick contact sheets and the shader worker for `effect` and `check` are also prepared directly by the CLI, with the same options and JSON output.

### Fixes

#### Leave maintainer release notes out of the npm package

The `agent-minecraft` package now ships only the launcher, README, license and agent skill. Release procedures stay in the repository.

#### Validate pack references in Go

Pack checks now report missing references alongside Minecraft codec and shader errors. The reference checker requires strict JSON and reads at most 64 MiB per resource.

## 0.2.0

The first combined release, for Minecraft Java Edition 26.4 with Java 25.

### Features

#### Install from npm

`npm install --global agent-minecraft` installs the CLI on macOS (arm64 and x64) and Linux x64. The native executable comes from a platform package that npm selects, with no install scripts. Standalone executables and their SHA-256 checksums are attached to the GitHub release.

#### One CLI for live clients and offline previews

The same native CLI controls real Minecraft clients and renders saved worlds, structures, blocks, items and post effects offline. Both use one set of release pins and the Minecraft Launcher's verified shared files, while each client session keeps its own game directory.
