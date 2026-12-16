package assets

import (
	"archive/zip"
	"errors"
	"os"
	"path/filepath"
	"testing"
)

func writeZip(t *testing.T, path string, files map[string]string) {
	t.Helper()
	out, err := os.Create(path)
	if err != nil {
		t.Fatal(err)
	}
	zw := zip.NewWriter(out)
	for name, text := range files {
		w, err := zw.Create(name)
		if err != nil {
			t.Fatal(err)
		}
		w.Write([]byte(text))
	}
	if err := zw.Close(); err != nil {
		t.Fatal(err)
	}
	out.Close()
}

func writeFile(t *testing.T, path, text string) {
	t.Helper()
	if err := os.MkdirAll(filepath.Dir(path), 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(path, []byte(text), 0o644); err != nil {
		t.Fatal(err)
	}
}

func client(t *testing.T) string {
	t.Helper()
	jar := filepath.Join(t.TempDir(), "client.jar")
	writeZip(t, jar, map[string]string{
		"assets/minecraft/models/block/a.json":   `{"from":"client"}`,
		"assets/minecraft/models/block/b.json":   `{"from":"client"}`,
		"assets/minecraft/models/block/bad.json": `[1]`,
	})
	return jar
}

func read(t *testing.T, a *Assets, name string) string {
	t.Helper()
	data, err := a.Read("models", name, ".json")
	if err != nil {
		t.Fatal(err)
	}
	if data == nil {
		return "<nil>"
	}
	return string(data)
}

func TestID(t *testing.T) {
	for value, want := range map[string]string{
		"stone": "minecraft:stone", "block/a": "minecraft:block/a", "mod:x/y.z": "mod:x/y.z", "a-b:c_d": "a-b:c_d",
	} {
		if got, err := ID(value); err != nil || got != want {
			t.Errorf("ID(%q) = %q, %v", value, got, err)
		}
	}
	for _, value := range []string{"", "Stone", "a:b:c", "a/../b", "mod:/x", "a//b", ":x", "x:", "a b"} {
		if _, err := ID(value); !errors.Is(err, ErrInvalidID) {
			t.Errorf("ID(%q) accepted", value)
		}
	}
}

func TestZipPackOverlaysClient(t *testing.T) {
	pack := filepath.Join(t.TempDir(), "pack.zip")
	writeZip(t, pack, map[string]string{"assets/minecraft/models/block/a.json": `{"from":"pack"}`})
	a, err := Open(client(t), pack)
	if err != nil {
		t.Fatal(err)
	}
	defer a.Close()
	if got := read(t, a, "block/a"); got != `{"from":"pack"}` {
		t.Fatal(got)
	}
	if got := read(t, a, "minecraft:block/b"); got != `{"from":"client"}` {
		t.Fatal(got)
	}
	if got := read(t, a, "block/none"); got != "<nil>" {
		t.Fatal(got)
	}
	if _, err := a.Read("models", "../x", ".json"); !errors.Is(err, ErrInvalidID) {
		t.Fatal(err)
	}
}

func TestDirectoryPackOverlaysClientAndStaysInside(t *testing.T) {
	root := t.TempDir()
	pack := filepath.Join(root, "pack")
	writeFile(t, filepath.Join(pack, "assets/minecraft/models/block/a.json"), `{"from":"dir"}`)
	writeFile(t, filepath.Join(root, "secret.json"), `{"from":"outside"}`)
	writeFile(t, filepath.Join(pack, "real.json"), `{"from":"linked"}`)
	models := filepath.Join(pack, "assets/minecraft/models/block")
	if err := os.Symlink(filepath.Join(root, "secret.json"), filepath.Join(models, "escape.json")); err != nil {
		t.Skip("symlinks unavailable:", err)
	}
	os.Symlink(filepath.Join(pack, "real.json"), filepath.Join(models, "inside.json"))
	os.Symlink(filepath.Join(root, "gone.json"), filepath.Join(models, "b.json"))
	os.Mkdir(filepath.Join(models, "folder.json"), 0o755)

	// Open through a symlinked pack path, as the real path is what is compared.
	link := filepath.Join(root, "link")
	os.Symlink(pack, link)
	a, err := Open(client(t), link)
	if err != nil {
		t.Fatal(err)
	}
	defer a.Close()
	if got := read(t, a, "block/a"); got != `{"from":"dir"}` {
		t.Fatal(got)
	}
	if got := read(t, a, "block/inside"); got != `{"from":"linked"}` {
		t.Fatal(got)
	}
	if got := read(t, a, "block/b"); got != `{"from":"client"}` { // a broken link falls through
		t.Fatal(got)
	}
	if got := read(t, a, "block/folder"); got != "<nil>" {
		t.Fatal(got)
	}
	if _, err := a.Read("models", "block/escape", ".json"); err == nil {
		t.Fatal("read a file outside the pack")
	}
}

func TestOptionalSources(t *testing.T) {
	pack := t.TempDir()
	writeFile(t, filepath.Join(pack, "assets/minecraft/models/block/a.json"), `{"from":"dir"}`)
	a, err := Open("", pack)
	if err != nil {
		t.Fatal(err)
	}
	if got := read(t, a, "block/b"); got != "<nil>" {
		t.Fatal(got)
	}
	a.Close()
	a, err = Open(client(t), "")
	if err != nil {
		t.Fatal(err)
	}
	defer a.Close()
	if got := read(t, a, "block/a"); got != `{"from":"client"}` {
		t.Fatal(got)
	}
	if _, err := Open(client(t), filepath.Join(pack, "missing.zip")); err == nil {
		t.Fatal("opened a missing pack")
	}
}

func TestJSONCachesAndRejectsNonObjects(t *testing.T) {
	a, err := Open(client(t), "")
	if err != nil {
		t.Fatal(err)
	}
	defer a.Close()
	first, err := a.JSON("models", "block/a")
	if err != nil || first["from"] != "client" {
		t.Fatal(first, err)
	}
	first["from"] = "changed"
	again, _ := a.JSON("models", "minecraft:block/a")
	if again["from"] != "changed" {
		t.Fatal("not cached")
	}
	if missing, err := a.JSON("models", "block/none"); missing != nil || err != nil {
		t.Fatal(missing, err)
	}
	if _, err := a.JSON("models", "block/bad"); err == nil {
		t.Fatal("accepted an array")
	}
}
