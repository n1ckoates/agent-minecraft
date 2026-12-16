# Contributing to agent-minecraft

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

After changing the Go CLI, preview module or Java mod, rerun `./gradlew test installDist` and relaunch clients. You can [link the agent skill](docs/setup.md#agent-skill) directly from this checkout.

## How it works

The Go CLI resolves downloads and launches either the [preview renderer](docs/preview.md) or a JVM for each [live session](docs/live.md). Subsequent commands reuse the session’s JVM. The CLI exchanges newline-delimited JSON with the Fabric mod over a Unix socket in a private session directory. A mixin dispatches commands on the Minecraft tick thread. Each session runs commands serially. The client disables pointer capture so background sessions can coexist.

## Checks

```sh
./gradlew test installDist
(cd cli && go vet ./...)
node --test scripts/*.test.mjs
```

Unit tests run without launching Minecraft. Live checks are manual and need a display. Keep project-specific scenarios in their own repositories. See [Releases](docs/releases.md) for change files, local package checks and publishing.

## Updating Minecraft

This checkout targets one stable release at a time. `agent-minecraft --version` reports the tool version and its pinned requirements. Ordinary builds and launches use those pins. Run the updater separately when moving to the latest stable release.

```sh
./gradlew updateMinecraft
git diff -- package.json
git status --short .changeset
# Switch to the listed JDK if it changed.
./gradlew test installDist
./gradlew :smokeTest
./gradlew :preview:smokeTest
```

The updater checks Mojang's release metadata and a compatible stable Fabric Loader before changing the file. Rebuild and relaunch clients after a change. Startup checks the private Minecraft members used by snapshots before opening the control socket. If a member moved, the error identifies each affected feature and the client log.

A change to the Minecraft release also creates a major change file. The preview smoke test generates disposable fixtures and checks Vulkan and OpenGL. Inspect `preview/build/smoke/contact-sheet.png`. The live smoke test opens a hidden client, checks the title screen, events, diagnostics, screenshots and video, then closes it. It needs a graphical session and FFmpeg with libx264. Reports and captures go in `build/smoke/<session>/`.

For multiplayer checks, start a disposable offline-mode server bound to loopback separately. Run `./gradlew :smokeTest -Pserver=127.0.0.1:25587` with its port. Use a spawn with room to move and a nearby entity. The client accepts server packs, sends `/list` to elicit chat, checks TAB, movement, inventory and targeting, records in-world footage and reconnects. An item in the inventory and a server pack give the most coverage. Review warnings and skipped checks in `report.json`. Neither smoke path runs during `test` or `build`.
