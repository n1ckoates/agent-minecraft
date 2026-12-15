package main

import (
	"crypto/sha1"
	"fmt"
	"os"
	"path/filepath"
	"reflect"
	"testing"
)

func TestPreviewUsesOnlyVanilla(t *testing.T) {
	shared, local := t.TempDir(), t.TempDir()
	artifact := `"url":"https://unused.invalid/a","sha1":"` + abcSHA1 + `","size":3`
	// No asset index or Fabric profile. Everything an offline render needs is present.
	game := `{"id":"1.0","javaVersion":{"majorVersion":25},"downloads":{"client":{` + artifact + `}},
          "libraries":[{"name":"example:lib:1","downloads":{"artifact":{"path":"example.jar",` + artifact + `}}}]}`
	p := release{minecraftVersion: "1.0", versionSHA1: fmt.Sprintf("%x", sha1.Sum([]byte(game))), java: 25}
	jar := filepath.Join(shared, "versions", "1.0", "1.0.jar")
	lib := filepath.Join(shared, "libraries", "example.jar")
	for _, dir := range []string{filepath.Dir(jar), filepath.Dir(lib)} {
		if err := os.MkdirAll(dir, 0700); err != nil {
			t.Fatal(err)
		}
	}
	write(t, filepath.Join(shared, "versions", "1.0", "1.0.json"), game)
	write(t, jar, "abc")
	write(t, lib, "abc")
	before := snapshotTree(t, shared)
	rt, err := p.installRuntime(shared, local, vanilla)
	if err != nil {
		t.Fatal(err)
	}
	if !reflect.DeepEqual(rt.Classpath, []string{lib, jar}) || rt.Assets != "" || rt.MainClass != "" {
		t.Fatalf("unexpected preview runtime %+v", rt)
	}
	if !reflect.DeepEqual(before, snapshotTree(t, shared)) {
		t.Fatal("modified launcher files")
	}
	entries, err := os.ReadDir(local)
	if err != nil || len(entries) != 1 || entries[0].Name() != ".lock" {
		t.Fatalf("unexpected private files %v %v", entries, err)
	}
}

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
