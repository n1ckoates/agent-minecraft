# agent-minecraft

A command-line tool that lets coding agents control real Minecraft clients and render builds and assets.

![agent-minecraft walks up to a cherry sapling, uses bone meal to grow it, steps back and saves a screenshot of the tree.](.github/assets/demo.gif)

- **[Live sessions](#first-session)** — Move a player, inspect the world, take screenshots and record video in Minecraft: Java Edition.
- **[Multiplayer](docs/live.md#multiple-players)** — Control multiple players on a local server and compare what each one sees.
- **[Build and asset previews](docs/preview.md)** — Render worlds, structures, blocks, items and textures as PNGs without launching the game.
- **[Resource packs](docs/preview.md#pack-checks-and-effects)** — Find missing assets and test post-processing shaders with Minecraft’s own code.

## Installation

```sh
npm install -g agent-minecraft
```

Requires Java 25 and a licensed copy of Minecraft: Java Edition. Supports Minecraft 26.4 on macOS (Apple Silicon or Intel) and Linux x64. See [setup](docs/setup.md) for standalone binaries and other installation options.

## Quick start

Render the cherry sapling from the demo without starting a client or server.

```sh
agent-minecraft preview block cherry_sapling sapling.png
```

Open `sapling.png` to see the result. The first run downloads any missing Minecraft files.

### First session

Start a trusted offline-mode development server bound to `127.0.0.1:25565`. The client automatically accepts server resource packs.

Walk forward for 20 ticks (about a second), inspect the player’s surroundings and capture the view.

```sh
agent-minecraft launch
agent-minecraft connect 127.0.0.1:25565
agent-minecraft move forward 20
agent-minecraft snapshot
agent-minecraft screenshot world.png
agent-minecraft close
```

`snapshot` returns JSON with the player’s position, inventory and nearby entities. Open `world.png` to see the same scene from the player’s perspective.

The client runs in a hidden window by default. Use `launch --headed` to watch. Live sessions and GPU effects require a graphical desktop. [Video recording](docs/live.md#recording) also requires FFmpeg.

## For coding agents

Install the [agent skill](skills/agent-minecraft/SKILL.md) in your project.

```sh
npx skills add n1ckoates/agent-minecraft
```

Start a new agent session and try asking it to compare two views.

> Join my local test server as two players. Have them face each other, then take a screenshot from each player’s perspective.

## Documentation

[Setup](docs/setup.md) · [Live commands](docs/live.md#commands) · [Build and asset previews](docs/preview.md) · [Contributing](CONTRIBUTING.md)

## License

[MIT](LICENSE) covers the tool. Minecraft and its dependencies remain subject to their own terms and are downloaded separately.
