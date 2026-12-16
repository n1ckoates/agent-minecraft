package bundle

import (
	"archive/zip"
	"bytes"
	"encoding/json"
	"os"
	"testing"
)

// Plain builds bundle nothing. Embedded builds bundle the checkout's current
// pins and two readable JARs. Run go test -tags embedded ./internal/bundle
// after ./gradlew installDist to check the generated files.
func TestBundle(t *testing.T) {
	if Metadata == nil {
		if ModJar != nil || PreviewJar != nil {
			t.Fatal("partial bundle without metadata")
		}
		return
	}
	source, err := os.ReadFile("../../../package.json")
	if err != nil {
		t.Fatal(err)
	}
	if !bytes.Equal(Metadata, source) {
		t.Error("bundled package.json differs from the checkout, run ./gradlew installDist")
	}
	var pkg struct{ Version string }
	if err := json.Unmarshal(Metadata, &pkg); err != nil || pkg.Version == "" {
		t.Errorf("bundled package.json has no version: %v", err)
	}
	// Each JAR must open and hold the entry its launcher relies on.
	for name, want := range map[string]struct {
		data  []byte
		entry string
	}{
		"mod":     {ModJar, "fabric.mod.json"},
		"preview": {PreviewJar, "com/nickoates/agentminecraft/preview/SaveWorker.class"},
	} {
		jar, err := zip.NewReader(bytes.NewReader(want.data), int64(len(want.data)))
		if err != nil {
			t.Errorf("%s JAR: %v", name, err)
			continue
		}
		if _, err := jar.Open(want.entry); err != nil {
			t.Errorf("%s JAR: %v", name, err)
		}
	}
}
