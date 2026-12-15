package main

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestReleaseInputs(t *testing.T) {
	root := t.TempDir()
	data, err := os.ReadFile("../minecraft.properties")
	if err != nil {
		t.Fatal(err)
	}
	for _, bad := range []string{"minecraft.version=../escape", "java.version=-1", "fabric.loader.size=abc", "fabric.loader.sha1=abc", "minecraft.sha1=123", "fabric.loader.version="} {
		fields := strings.Split(string(data), "\n")
		key, _, _ := strings.Cut(bad, "=")
		for i, line := range fields {
			if strings.HasPrefix(line, key+"=") {
				fields[i] = bad
			}
		}
		if err := os.WriteFile(filepath.Join(root, "minecraft.properties"), []byte(strings.Join(fields, "\n")), 0600); err != nil {
			t.Fatal(err)
		}
		if _, err := readRelease(root); err == nil {
			t.Errorf("accepted %s", bad)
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
