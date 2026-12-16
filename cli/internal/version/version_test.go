package version

import (
	"encoding/json"
	"os"
	"strings"
	"testing"
)

func TestReleaseInputs(t *testing.T) {
	data, err := os.ReadFile("../../../package.json")
	if err != nil {
		t.Fatal(err)
	}
	if _, err := Parse(data); err != nil {
		t.Fatal(err)
	}
	for _, key := range []string{"version", "sha1", "java", "fabricLoader.size", "fabricLoader.version", "fabricLoader.sha1"} {
		var pkg map[string]any
		if err := json.Unmarshal(data, &pkg); err != nil {
			t.Fatal(err)
		}
		fields := pkg["minecraft"].(map[string]any)
		if _, name, ok := strings.Cut(key, "."); ok {
			fields = fields["fabricLoader"].(map[string]any)
			key = name
		}
		fields[key] = "../escape"
		bad, _ := json.Marshal(pkg)
		if _, err := Parse(bad); err == nil {
			t.Errorf("accepted invalid %s", key)
		}
	}
}
