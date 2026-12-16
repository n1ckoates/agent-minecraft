package main

import "testing"

func TestPrivateHome(t *testing.T) {
	t.Setenv("AGENT_MINECRAFT_HOME", "relative")
	if _, err := stateHome(); err == nil {
		t.Fatal("accepted a relative state directory")
	}
	root := t.TempDir()
	t.Setenv("AGENT_MINECRAFT_HOME", root)
	if got, err := stateHome(); err != nil || got != root {
		t.Fatalf("expected %s, got %s, %v", root, got, err)
	}
}
