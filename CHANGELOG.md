# Changelog

All notable changes to agent-minecraft. Entries come from the files in `.changeset/` (see [docs/releases.md](docs/releases.md)). Each version targets one Minecraft Java Edition release, named in its GitHub release.

## 0.2.0

The first combined release, for Minecraft Java Edition 26.4 with Java 25.

### Features

#### Install from npm

`npm install --global agent-minecraft` installs the CLI on macOS (arm64 and x64) and Linux x64. The native executable comes from a platform package that npm selects, with no install scripts. Standalone executables and their SHA-256 checksums are attached to the GitHub release.

#### One CLI for live clients and offline previews

The same native CLI controls real Minecraft clients and renders saved worlds, structures, blocks, items and post effects offline. Both use one set of release pins and the Minecraft Launcher's verified shared files, while each client session keeps its own game directory.
