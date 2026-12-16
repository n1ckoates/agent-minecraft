package preview

import (
	"archive/zip"
	"bytes"
	"fmt"

	"github.com/n1ckoates/agent-minecraft/cli/internal/preview/world"
)

// BlockDefaults extracts the registry at build time. Read the generated resource
// directly from the embedded bytes so CPU previews need no JVM or extracted JAR.
func blockDefaults(renderer []byte) (map[string]string, error) {
	jar, err := zip.NewReader(bytes.NewReader(renderer), int64(len(renderer)))
	if err != nil {
		return nil, fmt.Errorf("open embedded preview JAR (run ./gradlew installDist): %w", err)
	}
	f, err := jar.Open("defaults.properties")
	if err != nil {
		return nil, fmt.Errorf("read embedded block defaults: %w", err)
	}
	defer f.Close()
	return world.ParseDefaults(f)
}
