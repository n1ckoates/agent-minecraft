package minecraft

import (
	"crypto/sha1"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"reflect"
	"runtime"
	"strings"
	"testing"
	"time"

	"github.com/n1ckoates/agent-minecraft/cli/internal/version"
)

func currentRelease(t *testing.T) version.Release {
	t.Helper()
	pins, err := version.Read("../../../package.json")
	if err != nil {
		t.Fatal(err)
	}
	return pins
}

func TestHome(t *testing.T) {
	root := filepath.Join(t.TempDir(), "Launcher Folder")
	t.Setenv("MINECRAFT_HOME", root)
	if home, err := Home(); err != nil || home != root {
		t.Fatalf("got %s: %v", home, err)
	}
	t.Setenv("MINECRAFT_HOME", "relative")
	if _, err := Home(); err == nil {
		t.Fatal("relative launcher path accepted")
	}
}

func TestVanillaUsesOnlyVanillaFiles(t *testing.T) {
	shared, local := t.TempDir(), t.TempDir()
	artifact := `"url":"https://unused.invalid/a","sha1":"` + abcSHA1 + `","size":3`
	// No asset index or Fabric profile. Everything an offline render needs is present.
	game := `{"id":"1.0","javaVersion":{"majorVersion":25},"downloads":{"client":{` + artifact + `}},
          "libraries":[{"name":"example:lib:1","downloads":{"artifact":{"path":"example.jar",` + artifact + `}}}]}`
	p := version.Release{Minecraft: "1.0", MinecraftSHA1: fmt.Sprintf("%x", sha1.Sum([]byte(game))), Java: 25}
	jar := filepath.Join(shared, "versions", "1.0", "1.0.jar")
	lib := filepath.Join(shared, "libraries", "example.jar")
	for _, dir := range []string{filepath.Dir(jar), filepath.Dir(lib)} {
		if err := os.MkdirAll(dir, 0700); err != nil {
			t.Fatal(err)
		}
	}
	write(t, filepath.Join(shared, "versions", "1.0", "1.0.json"), game)
	write(t, jar, "abc")
	installer := Installer{Release: p, Launcher: shared, Private: local}
	// Native renders need just the pinned JAR. The unavailable library must not be fetched.
	resources, err := installer.Install(Resources)
	if err != nil || !reflect.DeepEqual(resources.Classpath, []string{jar}) || resources.ClientJar != jar {
		t.Fatalf("unexpected resource runtime %+v: %v", resources, err)
	}
	write(t, lib, "abc")
	before := snapshotTree(t, shared)
	rt, err := installer.Install(Vanilla)
	if err != nil {
		t.Fatal(err)
	}
	if !reflect.DeepEqual(rt.Classpath, []string{lib, jar}) || rt.ClientJar != jar || rt.Assets != "" || rt.MainClass != "" {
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

// Set AGENT_MINECRAFT_COLD_RUNTIME to an absolute, empty scratch directory to download and
// verify everything from the network, about 600 MB.
func TestColdInstallIntoScratch(t *testing.T) {
	root := os.Getenv("AGENT_MINECRAFT_COLD_RUNTIME")
	if root == "" {
		t.Skip("set AGENT_MINECRAFT_COLD_RUNTIME to an empty scratch directory")
	}
	if entries, _ := os.ReadDir(root); len(entries) > 0 {
		t.Fatalf("%s is not empty", root)
	}
	local := t.TempDir()
	start := time.Now()
	files := captureStdout(t, func() Runtime {
		files, err := Installer{Release: currentRelease(t), Launcher: root, Private: local}.Install(FullClient)
		if err != nil {
			t.Fatal(err)
		}
		return files
	})
	t.Logf("cold install took %v", time.Since(start))
	checkRuntime(t, root, local, files)
	before := snapshotTree(t, root)
	for path := range snapshotTree(t, root) {
		if strings.HasSuffix(path, ".part") {
			t.Errorf("partial file left: %s", path)
		}
	}

	start = time.Now()
	again, err := Installer{Release: currentRelease(t), Launcher: root, Private: local}.Install(FullClient)
	if err != nil {
		t.Fatal(err)
	}
	t.Logf("warm install took %v", time.Since(start))
	if !reflect.DeepEqual(again, files) {
		t.Error("warm result differs from cold result")
	}

	if !reflect.DeepEqual(before, snapshotTree(t, root)) {
		t.Error("warm install changed shared cache")
	}
}

func checkRuntime(t *testing.T, root, local string, files Runtime) {
	version := currentRelease(t).Minecraft
	if files.MainClass != knotMainClass || files.MinecraftVersion != currentRelease(t).Minecraft {
		t.Errorf("unexpected main class or version: %+v", files)
	}
	if files.Assets != filepath.Join(root, "assets") || files.AssetIndex == "" {
		t.Errorf("assets = %q, index = %q", files.Assets, files.AssetIndex)
	}
	if _, err := os.Stat(filepath.Join(files.Assets, "indexes", files.AssetIndex+".json")); err != nil {
		t.Error(err)
	}
	if len(files.Classpath) < 20 || files.Classpath[len(files.Classpath)-1] != filepath.Join(root, "versions", version, version+".jar") || files.ClientJar != files.Classpath[len(files.Classpath)-1] {
		t.Errorf("unexpected classpath %q", files.Classpath)
	}
	keys := map[string]bool{}
	for _, entry := range files.Classpath {
		if !strings.HasPrefix(entry, root+string(filepath.Separator)) {
			t.Errorf("classpath entry outside root: %s", entry)
		}
		if info, err := os.Stat(entry); err != nil || !info.Mode().IsRegular() {
			t.Errorf("classpath entry missing: %s", entry)
		}
		if keys[entry] {
			t.Errorf("duplicate classpath entry %s", entry)
		}
		keys[entry] = true
	}
	loaderVersion := currentRelease(t).FabricLoader
	loader := filepath.Join(root, "libraries", "net", "fabricmc", "fabric-loader",
		loaderVersion, "fabric-loader-"+loaderVersion+".jar")
	if !keys[loader] {
		t.Error("Fabric Loader missing from classpath")
	}
	joined := strings.Join(files.JVMArgs, "\n")
	if strings.Contains(joined, "${") || strings.Contains(joined, "-cp") {
		t.Errorf("unresolved JVM arguments %q", files.JVMArgs)
	}
	if !strings.Contains(joined, "-Djava.library.path="+filepath.Join(local, "natives", "java")) {
		t.Errorf("natives path missing from %q", files.JVMArgs)
	}
	if runtime.GOOS == "darwin" && files.JVMArgs[0] != "-XstartOnFirstThread" {
		t.Errorf("macOS needs -XstartOnFirstThread first: %q", files.JVMArgs)
	}
}

func captureStdout(t *testing.T, run func() Runtime) Runtime {
	t.Helper()
	reader, writer, err := os.Pipe()
	if err != nil {
		t.Fatal(err)
	}
	original := os.Stdout
	os.Stdout = writer
	output := make(chan []byte)
	go func() {
		data, _ := io.ReadAll(reader)
		output <- data
	}()
	defer func() {
		os.Stdout = original
		writer.Close()
		if data := <-output; len(data) > 0 {
			t.Errorf("wrote to stdout: %q", data)
		}
	}()
	return run()
}
