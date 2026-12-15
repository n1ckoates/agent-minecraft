package main

import (
	"encoding/json"
	"os"

	"strings"
	"testing"
)

func TestReleaseInputs(t *testing.T) {
	data, err := os.ReadFile("../package.json")
	if err != nil {
		t.Fatal(err)
	}
	if _, err := parseRelease(data); err != nil {
		t.Fatal(err)
	}
	for _, key := range []string{"version", "sha1", "java", "fabricLoader.size", "fabricLoader.version", "fabricLoader.sha1"} {
		var pkg object
		if err := json.Unmarshal(data, &pkg); err != nil {
			t.Fatal(err)
		}
		fields := pkg["minecraft"].(object)
		if _, name, ok := strings.Cut(key, "."); ok {
			fields = fields["fabricLoader"].(object)
			key = name
		}
		fields[key] = "../escape"
		bad, _ := json.Marshal(pkg)
		if _, err := parseRelease(bad); err == nil {
			t.Errorf("accepted invalid %s", key)
		}
	}
}

func TestStartupDiagnostic(t *testing.T) {
	s := newSession(t.TempDir(), "test")
	if err := os.MkdirAll(s.dir, 0700); err != nil {
		t.Fatal(err)
	}
	const report = "AGENT_MINECRAFT_ACCESS: Minecraft test lacks 1 private member\nAGENT_MINECRAFT_ACCESS:   chat history\nAGENT_MINECRAFT_ACCESS:     field Chat.missing: not found\n"
	if err := os.WriteFile(s.log, []byte("other log text\n"+report+"crash report\n"+report), 0600); err != nil {
		t.Fatal(err)
	}
	got := s.startupError("exited").Error()
	if strings.Count(got, "Chat.missing") != 1 || !strings.Contains(got, "chat history") || !strings.Contains(got, s.log) || strings.Contains(got, "other log text") {
		t.Fatal(got)
	}
}
