//go:build embedded

package bundle

import _ "embed"

// Metadata is the source package.json with the release pins.
//
//go:embed package.json
var Metadata []byte

// ModJar is the Fabric mod installed into each session's game directory.
//
//go:embed agent-minecraft-mod.jar
var ModJar []byte

// PreviewJar is the offline renderer.
//
//go:embed preview.jar
var PreviewJar []byte
