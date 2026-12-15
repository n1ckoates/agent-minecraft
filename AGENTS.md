# Working on agent-minecraft

Work on main. Read README.md for supported operations and limitations. Use Go 1.24+ for the CLI and Java 25 for the Fabric mod. Keep tick scheduling, observations and all game access in Java. Run `go vet ./...` from `cli/`. Keep filtering and aggregation in shell tools. Run `./gradlew test installDist` to refresh the local CLI and mod. Keep the CLI independent of any specific server, plugin, or test map.

The client must be real Minecraft. Return what the client observed, distinguishing tracked entities, line of sight and rendered pixels. Keep game access on the game thread. Use private per-session IPC, dedicated game directories and disposable loopback servers for local tests. Never read personal launcher credentials, accept a EULA on anyone's behalf, or expose a development server. Do not commit runtime downloads, game assets, session files, worlds or credentials.

Update CLI help, the skill and documentation with behavior changes. Verify the paths you describe from outside this checkout. Keep game-specific scenarios in the consuming project.
