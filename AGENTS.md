# Working on agent-minecraft

Work on main. Read README.md for supported operations and limitations. Use Go 1.24+ for the CLI and the JDK in `package.json` for the Fabric mod and renderer. Keep tick scheduling, observations and game access in Java. Go resolves the shared Minecraft cache and launches either Java component. Read “Build and asset previews” in README.md for the renderer. Run `go vet ./...` from `cli/`. Keep filtering and aggregation in shell tools. Run `./gradlew test installDist` to refresh the local CLI and mod. Keep the CLI independent of any specific server, plugin, or test map.

The client must be real Minecraft. Return what the client observed, distinguishing tracked entities, line of sight and rendered pixels. Keep game access on the game thread. Use private per-session IPC, dedicated game directories and disposable loopback servers for local tests. Never read personal launcher credentials, accept a EULA on anyone's behalf, or expose a development server. Do not commit runtime downloads, game assets, session files, worlds or credentials.

Update CLI help, the skill and documentation with behavior changes. Verify the paths you describe from outside this checkout. Keep game-specific scenarios in the consuming project.

Treat the launcher cache as shared user data. Use a fresh absolute `MINECRAFT_HOME` when testing downloads, corruption or concurrent installs. Never replace conflicting launcher files or touch accounts, profiles or personal game data. Keep test fixtures and tool state outside the shared cache.

## Minecraft upgrades

Maintain one stable release. Keep release pins in `package.json`. Run `./gradlew updateMinecraft` by itself, inspect the diff, select the required JDK and run `./gradlew test installDist`. Use `agent-minecraft --version` from a consuming directory. Use the installer's ordered classpath throughout. Never glob cached JARs, which can include earlier releases.

Fix changed public APIs at compile time. Keep private Minecraft lookups in `Access.java` with a feature group and an expected type. Keep mixin targets required. Check the tick, final frame submission, hidden window, mouse grab, sound results, HUD chat and pack acknowledgment hooks on upgrades. Fabric Loader supplies mixins. A Fabric API tick callback alone would leave the other hooks and private action methods in place.

Run `./gradlew :smokeTest` with a graphical desktop and FFmpeg, then `./gradlew :smokeTest -Pserver=127.0.0.1:PORT` against a disposable offline server. Review the report, client log, screenshots and video in `build/smoke/<session>/`. Keep smoke tests manual and server setup separate.

Keep offline previews independent of live sessions. Separate model approximations from real shader results. Check registry defaults, pack codecs, item definitions, NBT layouts, display transforms and shader uniforms on upgrades. Run `./gradlew :preview:smokeTest` on a desktop with Vulkan and OpenGL. Inspect `preview/build/smoke/contact-sheet.png` before changing tolerances. Verify using a real pack outside this checkout.

## Distribution

Read docs/releases.md before changing packaging. Include one tracked Markdown file in .changeset/ per user-visible change. Use `knope document-change` or follow knope.toml. Minecraft target changes and breaking CLI or JSON changes are major, features minor and fixes patch. Leave version bumps, changelog generation, tags and publishing to the release workflow. No conventional commits are required.

Run `node --test scripts/*.test.mjs` and, after installDist, `node scripts/package.mjs` for local staging. Do not upload packages from a local test. Ship only our code, documentation and generated metadata. Keep the game, its libraries, assets and personal data out of every archive.
