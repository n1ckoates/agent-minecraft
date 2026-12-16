# Changelog

All notable changes to agent-minecraft. Entries come from the files in `.changeset/` (see [docs/releases.md](docs/releases.md)). Each version targets one Minecraft Java Edition release, named in its GitHub release.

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
