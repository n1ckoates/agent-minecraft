---
name: agent-minecraft
description: Preview Minecraft Java worlds, blocks, items, textures and shaders offline or control real clients for manual checks. Use to inspect a build, validate a pack, test a local server or Paper plugin, compare player perspectives and capture screenshots or video.
---

# Agent Minecraft

Use `agent-minecraft --version` from the consuming project and compare the pinned Minecraft and Java versions with its requirements. For an npm install use the local binary via `npx agent-minecraft`. For a source installation use the repository launcher after `./gradlew test installDist`.

- **Art, builds and packs** — read [Offline previews](references/preview.md). Start with `agent-minecraft preview --help`. No game session is needed. Check the JSON, warnings and rendered pixels. Offline images approximate the scene.
- **Timing, interaction, player visibility and real screenshots** — read [Live client checks](references/live.md). Use a fresh named client and a trusted disposable offline server bound to loopback. Run `agent-minecraft --help` for commands. Close every client you start.
- `agent-minecraft block X Y Z` reads a connected client's world. `agent-minecraft preview inspect SAVE X Y Z` reads a stopped save. `agent-minecraft preview block STATE OUT.png` renders a model.

Respect the project's server instructions. Never change production authentication, use personal launcher credentials or accept a EULA for the user. The installer reuses verified launcher files. For isolated downloads set `MINECRAFT_HOME` to an absolute scratch path. Use the same `AGENT_MINECRAFT_HOME` for every command in a session.
