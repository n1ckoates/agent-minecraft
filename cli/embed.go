//go:build embedded

package main

import "github.com/n1ckoates/agent-minecraft/cli/internal/bundle"

// Gradle writes these inputs to internal/bundle before the embedded build.
var metadata, modJar, previewJar = bundle.Metadata, bundle.ModJar, bundle.PreviewJar

func main() { launchCLI() }
