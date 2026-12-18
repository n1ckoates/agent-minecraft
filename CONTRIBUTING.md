# Contributing to agent-minecraft

Use Go 1.24+, Node 24 and the JDK pinned in [package.json](package.json). Check and rebuild from the repository root.

```sh
./gradlew format
./gradlew check installDist
```

Relaunch clients after rebuilding. Test changed commands outside the checkout to catch relative path bugs.

## Layout

- `cli/` is one Go module. Its commands in `cmd/` are `agent-minecraft`, the Gradle classpath resolver `bootstrap`, and the live test harness `smoke`. The packages in `internal/` handle installation, sessions, previews, recording and release metadata.
- `java/mod/` is the Fabric mod and `java/preview/` contains the Minecraft workers for saves, codecs and GPU effects. Go owns offline rendering and command handling in `cli/internal/preview/`. Each is an ordinary Gradle project, `:mod` and `:preview`.
- The root Gradle build resolves Minecraft for both Java projects, then writes `package.json` and their JARs to `cli/internal/bundle/`. These generated files are ignored. From `cli/`, `go build -tags embedded ./cmd/agent-minecraft` includes them. `installDist` puts that binary in `build/install/agent-minecraft/bin/`, and `./agent-minecraft` runs it.

## Integration tests

`cli/integration` runs the installed CLI from temporary directories against a small fixture pack drawn in code. It checks offline previews of textures, blocks, items, models, worlds, view batches, `inspect`, `slice` and errors. Assertions cover JSON output, exit codes, stderr, output paths and pixels. Renders are compared with goldens in `cli/integration/testdata/golden`. The suite uses the pinned client JAR and deliberately removes Java from the CLI’s PATH. Without `AGENT_MINECRAFT_BIN` the tests skip, so `go test ./...` stays offline. CI runs them after `installDist`.

```sh
./gradlew installDist
cd cli
AGENT_MINECRAFT_BIN="$PWD/../build/install/agent-minecraft/bin/agent-minecraft" go test -count=1 ./integration
```

After an intended rendering change, add `-update` to rewrite the goldens. Review the diff and the rendered PNGs before committing. Each golden is an 8×8 grid of average colours with a small tolerance for floating point differences between platforms. Labelled images such as contact sheets and slices use built-in bitmap fonts, so the tests check their plot cells and JSON instead.

Benchmarks time whole commands, including JVM startup. Compare runs on the same machine.

```sh
AGENT_MINECRAFT_BIN="$PWD/../build/install/agent-minecraft/bin/agent-minecraft" go test ./integration -run '^$' -bench . -benchtime 5x -count 3
```

## Design

- Go manages the launcher cache and starts Java. Use the installer’s ordered classpath. Globbing JARs can mix Minecraft versions.
- Java handles tick scheduling and observations. Give each session a private socket and game directory. Keep fixtures and tool state outside the cache.
- Go parses CLI syntax and sends typed requests. Java checks values against game rules. Each top-level request carries a protocol version `v`. The client rejects unsupported versions. Never resend a request after connecting. [protocol-cases.json](java/mod/src/test/resources/protocol-cases.json) holds the cases both test suites check.
- Previews run independently of live sessions. Distinguish approximate models from Minecraft shader output.

## API design philosophy

agent-minecraft should give agents a small set of commands that they can combine themselves. Before adding a command or flag, try the task with the existing CLI and ordinary shell tools. Keep project-specific scenarios in consuming projects.

- Prefer one clear way to do each thing. Choose the best default for the common case. If a better design makes an old command, flag or default redundant, change or remove it. Breaking changes are fine when they simplify the API.
- Return compact, predictable JSON. Give each fact one place in the output and use consistent names, units and indexing across commands. Keep routine responses small enough for an agent to read directly.
- Leave filtering and aggregation to shell tools. For example, to list sounds, pipe `agent-minecraft events` through `jq '.events[] | select(.type == "sound")'`. A filter in the CLI makes sense when it saves substantial work at the source, such as avoiding the cost of serializing every block in a large region.
- Keep timing-sensitive work in the client. `wait event sound` can check every tick and coordinate with other steps in a batch. A shell pipeline over past events serves a different purpose.
- Offer a higher-level operation alongside raw inputs when it saves significant time or context, or makes mistakes less likely. For example, setting a game option directly avoids navigating several menus, but raw inputs still let agents test the menus themselves.

## Formatting and linting

`./gradlew format` rewrites Java with google-java-format (AOSP style), Gradle Kotlin scripts with ktfmt, Go with gofmt, and the website, scripts and npm launcher with oxfmt. `./gradlew check` changes nothing. It runs the tests, checks formatting, compiles every Java source set with Error Prone, and runs go vet, Staticcheck and oxlint. CI runs the same check.

- [gradle/libs.versions.toml](gradle/libs.versions.toml) pins the Java and Kotlin tools. [tools/](tools) pins Staticcheck, the oxc tools and [Ultracite](https://www.ultracite.ai/) with lockfiles, keeping them out of the release manifest. Gradle installs them on first use. Staticcheck needs a newer Go than the CLI, so its first build may download that toolchain.
- oxfmt and oxlint use Ultracite's presets as published: [oxfmt.config.mts](oxfmt.config.mts) and [oxlint.config.mts](oxlint.config.mts) extend its oxfmt and core presets, and [web/oxlint.config.mts](web/oxlint.config.mts) adds the React and Next.js presets. The configs import the presets through [tools/ultracite.mts](tools/ultracite.mts), since only `tools/` has a `node_modules`. Change a preset rule in these configs, with a reason, rather than copying the preset.
- Go vet checks Linux and macOS. Staticcheck compares default and embedded builds using the real bundled JARs. Preview errors preserve the capitalization of the released CLI, so only that package tree omits the ST1005 style rule.
- All Java source sets compile with `-Werror`, including tests and smoke fixtures. Fix compiler and Error Prone warnings before submitting a change.
- Use a targeted suppression with a reason, such as `//lint:ignore`, only when a tool cannot see a real use.

## Documenting and packaging changes

Update CLI help, the [agent skill](skills/agent-minecraft/SKILL.md) and relevant docs. Add one [changeset](docs/releases.md#describing-changes) per user-visible change.

Follow the [packaging checks](docs/releases.md#local-checks). Ship only project code, docs and generated metadata. Leave versioning and publishing to CI.

## Minecraft upgrades

Run `./gradlew updateMinecraft` separately. Review `package.json` and the generated major changeset. Select the pinned JDK, rebuild and check `agent-minecraft --version` outside the checkout.

Fix public API changes at compile time. Keep private lookups in `Access.java` with a feature group and expected type. Keep mixin targets required.

Smoke tests need a desktop with FFmpeg, Vulkan and OpenGL. Start a disposable offline server on loopback for the multiplayer check and substitute its port.

```sh
./gradlew :smokeTest
./gradlew :smokeTest -Pserver=127.0.0.1:25587
./gradlew :preview:smokeTest
```

Review the report, log and captures in `build/smoke/<session>/`. Inspect `java/preview/build/smoke/contact-sheet.png` before changing tolerances and verify previews with a real pack outside the checkout.
