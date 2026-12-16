package preview

import (
	"os"
	"testing"
)

func TestRendererCache(t *testing.T) {
	home := t.TempDir()
	a, err := rendererPath(home, []byte("first"))
	if err != nil {
		t.Fatal(err)
	}
	b, err := rendererPath(home, []byte("later"))
	if err != nil || a == b {
		t.Fatal("builds share a renderer", err)
	}
	write(t, a, "wrong")
	restored, err := rendererPath(home, []byte("first"))
	if err != nil || restored != a {
		t.Fatal("cache miss", err)
	}
	if got, err := os.ReadFile(a); err != nil || string(got) != "first" {
		t.Fatal("didn't repair corrupted renderer")
	}
}

func write(t *testing.T, path, text string) {
	t.Helper()
	if err := os.WriteFile(path, []byte(text), 0o644); err != nil {
		t.Fatal(err)
	}
}
