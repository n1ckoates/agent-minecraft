# Installation and setup

Use a licensed copy of Minecraft and follow the applicable game terms. With Java 25 and npm on PATH, run the CLI on demand or install it globally.

```sh
npx agent-minecraft@latest --version
npm install -g agent-minecraft@latest
```

Use the same install command to update, or replace `latest` with an exact version for a repeatable setup. Keep npm optional dependencies enabled. The launcher selects a matching binary without running an install script. Each native binary contains the control mod and the offline renderer. No Go, Gradle or source checkout is needed.

Standalone binaries for macOS (Apple Silicon and Intel) and Linux x64 are also built for [GitHub Releases](https://github.com/n1ckoates/agent-minecraft/releases). Verify the download against `SHA256SUMS`, rename it to `agent-minecraft`, mark it executable and put it on PATH. macOS Apple Silicon is the primary tested platform. The client and GPU effects need a graphical desktop. Recording additionally requires FFmpeg.

## Agent skill

Install the [skill](../skills/agent-minecraft/SKILL.md) in the project where you want to use it.

```sh
npx skills add n1ckoates/agent-minecraft
```

Alternatively, link the skill bundled with the global npm installation. Run the commands for your agent from the project directory.

```sh
skill="$(npm root -g)/agent-minecraft/skills/agent-minecraft"

# Codex
mkdir -p .agents/skills
ln -s "$skill" .agents/skills/agent-minecraft

# Claude Code
mkdir -p .claude/skills
ln -s "$skill" .claude/skills/agent-minecraft
```

To follow changes in a source checkout, set `skill` to the absolute path of its `skills/agent-minecraft` directory instead. Start a new agent session after installing or linking the skill.

## Shared Minecraft files

The installer uses the Minecraft Launcher's directory by default. On macOS this is `~/Library/Application Support/minecraft`, on Linux `~/.minecraft`. Set `MINECRAFT_HOME` to an absolute directory to use a custom installation or a disposable test cache. Both modes use this cache. An empty cache needs about 120 MB for previews and about 600 MB total for live clients.

The installer checks each file against the pinned release. It reuses `versions/<id>/<id>.jar`, `versions/<id>/<id>.json` and Maven paths under `libraries/`. Fabric JARs also live in `libraries/`. The game reads `assets/indexes/` and `assets/objects/` directly. Private tool files live under `~/.agent-minecraft` by default. Set `AGENT_MINECRAFT_HOME` to an absolute directory to isolate them. This includes the renderer, Fabric profile, extracted natives, optional FFmpeg and sessions. Each launch rechecks shared files and uses a separate game directory under `.sessions/`.

Missing files are downloaded as needed. Each file is verified before publication. Concurrent installs can share a directory on a filesystem supporting hard links. An existing file is never replaced. A different revision of the version JSON is left in place and the pinned copy goes under `.runtime/metadata/`. If an asset index ID has been reused, the game gets a private index under `.runtime/asset-views/` linked to the shared objects. For other conflicts the installer reports the path. Use a separate `MINECRAFT_HOME` if you want to keep a modified installation. No launcher accounts, profiles, worlds or settings are needed.
