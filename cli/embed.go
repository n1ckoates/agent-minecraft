//go:build embedded

package main

import _ "embed"

// Gradle stages these inputs alongside the Go sources in build/cli.
//
//go:embed package.json
var metadata []byte

//go:embed agent-minecraft-mod.jar
var modJar []byte

//go:embed preview.jar
var previewJar []byte

func main() { launchCLI() }
