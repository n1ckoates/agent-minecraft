//go:build !embedded

package bundle

// Without the embedded tag nothing is bundled.
var Metadata, ModJar, PreviewJar []byte
