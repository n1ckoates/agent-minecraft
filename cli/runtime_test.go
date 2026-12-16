package main

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"io/fs"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"reflect"
	"runtime"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

func rules(t *testing.T, text string) []rule {
	t.Helper()
	var result []rule
	if err := json.Unmarshal([]byte(strings.ReplaceAll(text, "'", `"`)), &result); err != nil {
		t.Fatal(err)
	}
	return result
}

func TestRulesSelectTheOperatingSystem(t *testing.T) {
	mac := rules(t, "[{'action':'allow','os':{'name':'osx'}}]")
	cases := []struct {
		rules []rule
		goos  string
		want  bool
	}{
		{nil, "osx", true},
		{[]rule{}, "osx", false},
		{mac, "osx", true},
		{mac, "linux", false},
		{rules(t, "[{'action':'allow','os':{'arch':'x86'}}]"), "osx", false},
		{rules(t, "[{'action':'allow'},{'action':'disallow','os':{'name':'osx'}}]"), "osx", false},
		{rules(t, "[{'action':'allow','features':{'is_demo_user':true}}]"), "osx", false},
	}
	for i, c := range cases {
		if got := allowed(c.rules, c.goos, "arm64"); got != c.want {
			t.Errorf("case %d: allowed = %v, want %v", i, got, c.want)
		}
	}
}

func TestNativesMatchTheProcessor(t *testing.T) {
	cases := []struct {
		name, arch string
		want       bool
	}{
		{"org.lwjgl:lwjgl:3:natives-macos-arm64", "arm64", true},
		{"org.lwjgl:lwjgl:3:natives-macos", "arm64", false},
		{"org.lwjgl:lwjgl:3:natives-macos", "x86_64", true},
		{"io.netty:kqueue:4:osx-aarch_64", "arm64", true},
		{"io.netty:kqueue:4:osx-x86_64", "arm64", false},
		{"org.lwjgl:lwjgl:3", "arm64", true},
	}
	for _, c := range cases {
		if got := nativeMatches(c.name, c.arch); got != c.want {
			t.Errorf("nativeMatches(%s, %s) = %v, want %v", c.name, c.arch, got, c.want)
		}
	}
}

func TestJVMArgumentsDropTheClasspathAndFillPlaceholders(t *testing.T) {
	var arguments []json.RawMessage
	text := `[{"rules":[{"action":"allow","os":{"name":"osx"}}],"value":["-XstartOnFirstThread"]},
		{"rules":[{"action":"allow","os":{"name":"windows"}}],"value":"-Xwindows"},
		"-Djava.library.path=${natives_directory}/java","-cp","${classpath}",
		"-Dbrand=${launcher_name}/${launcher_version}"]`
	if err := json.Unmarshal([]byte(text), &arguments); err != nil {
		t.Fatal(err)
	}
	got, err := vanillaJVMArgs(arguments, "/n", "osx", "arm64")
	if err != nil {
		t.Fatal(err)
	}
	want := []string{"-XstartOnFirstThread", "-Djava.library.path=/n/java", "-Dbrand=agent-minecraft/1"}
	if !reflect.DeepEqual(got, want) {
		t.Errorf("got %q, want %q", got, want)
	}
	if _, err := vanillaJVMArgs([]json.RawMessage{json.RawMessage(`"${new}"`)}, "/n", "osx", "arm64"); err == nil {
		t.Error("unknown placeholder accepted")
	}
}

func TestMetadataCannotEscapeTheCacheOrUsePlainHTTP(t *testing.T) {
	if got, err := mavenPath("a.b:c:1:x"); err != nil || got != "a/b/c/1/c-1-x.jar" {
		t.Errorf("mavenPath = %q, %v", got, err)
	}
	if got, _ := mavenPath("a.b:c:1"); got != "a/b/c/1/c-1.jar" {
		t.Errorf("mavenPath without classifier = %q", got)
	}
	if _, err := mavenPath("a:b"); err == nil {
		t.Error("short Maven name accepted")
	}
	for _, relative := range []string{"../evil", "/evil", "a/../../evil", ".", ""} {
		if _, err := inside("/cache", relative); err == nil {
			t.Errorf("inside accepted %q", relative)
		}
	}
	if got, err := inside("/cache", "a/../b"); err != nil || got != "/cache/b" {
		t.Errorf("inside = %q, %v", got, err)
	}
	if _, err := newItem("/cache/a", "http://example.invalid/a", "", -1); err == nil {
		t.Error("plain HTTP accepted")
	}
	if _, err := newItem("/cache/a", "https://example.invalid/a", "ABC", -1); err == nil {
		t.Error("bad hash accepted")
	}
}

func TestPlatformNamesAndArtifactKeys(t *testing.T) {
	if osName("darwin") != "osx" || osName("linux") != "linux" {
		t.Error("unexpected OS mapping")
	}
	if archName("arm64") != "arm64" || archName("386") != "x86" || archName("amd64") != "x86_64" {
		t.Error("unexpected architecture mapping")
	}
	if artifactKey("a:b:1") != "a:b" || artifactKey("a:b:1:natives-macos") != "a:b:natives-macos" {
		t.Error("unexpected artifact key")
	}
}

const abcSHA1 = "a9993e364706816aba3e25717850c26c9cd0d89d"

func TestCorruptionIsDetectedByHashAndTruncationBySize(t *testing.T) {
	file := filepath.Join(t.TempDir(), "a")
	write(t, file, "abc")
	item := item{path: file, url: "https://example.invalid/a", sha1: abcSHA1, size: 3}
	expectMatch(t, file, item, true)
	write(t, file, "abd")
	expectMatch(t, file, item, false)

	write(t, file, "ab")
	expectMatch(t, file, item, false)

	profile := item
	profile.sha1, profile.size = "", -1
	write(t, file, `{"libraries":[]}`)
	expectMatch(t, file, profile, true)
	write(t, file, `{"libraries":`)
	expectMatch(t, file, profile, false)
}

func TestFetchRetriesUntilTheHashMatches(t *testing.T) {
	shortenRetries(t)
	var requests atomic.Int32
	server := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("User-Agent") != "agent-minecraft" {
			t.Errorf("User-Agent = %q", r.Header.Get("User-Agent"))
		}
		switch r.URL.Path {
		case "/flaky":
			if requests.Add(1) == 1 {
				io.WriteString(w, "abd")
				return
			}
			io.WriteString(w, "abc")
		case "/large":
			io.WriteString(w, "abcd")
		case "/missing":
			http.NotFound(w, r)
		case "/plain":
			http.Redirect(w, r, "http://127.0.0.1:1/flaky", http.StatusFound)
		}
	}))
	defer server.Close()
	client := server.Client()
	client.CheckRedirect = httpsRedirects
	directory := t.TempDir()
	ctx := context.Background()

	target := filepath.Join(directory, "nested", "a")
	flaky, _ := newItem(target, server.URL+"/flaky", abcSHA1, 3)
	if err := fetch(ctx, client, flaky); err != nil {
		t.Fatal(err)
	}
	if data, _ := os.ReadFile(target); string(data) != "abc" || requests.Load() != 2 {
		t.Errorf("got %q after %d requests", data, requests.Load())
	}
	if _, err := os.Stat(target + ".part"); !os.IsNotExist(err) {
		t.Error("partial file left behind")
	}
	// A verified file needs no request.
	if err := fetch(ctx, client, flaky); err != nil || requests.Load() != 2 {
		t.Errorf("refetched a verified file: %v", err)
	}

	for _, path := range []string{"/large", "/missing", "/plain"} {
		bad, _ := newItem(filepath.Join(directory, strings.TrimPrefix(path, "/")), server.URL+path, abcSHA1, 3)
		if err := fetch(ctx, client, bad); err == nil {
			t.Errorf("%s accepted", path)
		}
		if _, err := os.Stat(bad.path); !os.IsNotExist(err) {
			t.Errorf("%s left a file", path)
		}
		if _, err := os.Stat(bad.path + ".part"); !os.IsNotExist(err) {
			t.Errorf("%s left a partial file", path)
		}
	}
}

func TestFetchAllStopsAtTheFirstFailure(t *testing.T) {
	shortenRetries(t)
	server := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/bad" {
			http.NotFound(w, r)
			return
		}
		io.WriteString(w, "abc")
	}))
	defer server.Close()
	directory := t.TempDir()
	items := map[string]item{}
	for i := range 50 {
		name := "good" + string(rune('a'+i%26)) + string(rune('a'+i/26))
		good, _ := newItem(filepath.Join(directory, name), server.URL+"/"+name, abcSHA1, 3)
		items[good.path] = good
	}
	if err := fetchAll(context.Background(), server.Client(), items); err != nil {
		t.Fatal(err)
	}
	bad, _ := newItem(filepath.Join(directory, "bad"), server.URL+"/bad", abcSHA1, 3)
	items[bad.path] = bad
	if err := fetchAll(context.Background(), server.Client(), items); err == nil ||
		!strings.Contains(err.Error(), "/bad") {
		t.Errorf("fetchAll error = %v", err)
	}
}

func currentRelease(t *testing.T) release {
	t.Helper()
	pins, err := readRelease("..")
	if err != nil {
		t.Fatal(err)
	}
	return pins
}

func TestLauncherCache(t *testing.T) {
	root := filepath.Join(t.TempDir(), "Launcher Folder")
	t.Setenv("MINECRAFT_HOME", root)
	if home, err := minecraftHome(); err != nil || home != root {
		t.Fatalf("got %s: %v", home, err)
	}
	t.Setenv("MINECRAFT_HOME", "relative")
	if _, err := minecraftHome(); err == nil {
		t.Fatal("relative launcher path accepted")
	}

	source := filepath.Join(t.TempDir(), "client.jar")
	write(t, source, "abc")
	target := item{path: filepath.Join(root, "versions", "1", "1.jar"), url: "https://example.invalid/1.jar", sha1: abcSHA1, size: 3}
	if err := os.MkdirAll(filepath.Dir(target.path), 0o755); err != nil {
		t.Fatal(err)
	}
	write(t, target.path, "abc")
	before := snapshotTree(t, root)
	// A nil HTTP client ensures a cache hit never tries to download.
	if err := fetch(context.Background(), nil, target); err != nil {
		t.Fatal(err)
	}
	if !reflect.DeepEqual(before, snapshotTree(t, root)) {
		t.Error("valid launcher cache was rewritten")
	}
	if err := publish(source, target); err != nil {
		t.Fatalf("identical winner not reused: %v", err)
	}
	write(t, target.path, "bad")
	for _, err := range []error{fetch(context.Background(), nil, target), publish(source, target)} {
		if !errors.Is(err, errConflict) {
			t.Errorf("expected conflict, got %v", err)
		}
	}
	if data, _ := os.ReadFile(target.path); string(data) != "bad" {
		t.Error("overwrote launcher file")
	}
}

func TestConcurrentDownloads(t *testing.T) {
	ready := make(chan struct{}, 2)
	resume := make(chan struct{})
	server := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		ready <- struct{}{}
		<-resume
		io.WriteString(w, "abc")
	}))
	defer server.Close()
	dir := t.TempDir()
	target, _ := newItem(filepath.Join(dir, "lib.jar"), server.URL, abcSHA1, 3)
	result := make(chan error, 2)
	for range 2 {
		go func() { result <- fetch(context.Background(), server.Client(), target) }()
	}
	for range 2 {
		select {
		case <-ready:
		case <-time.After(5 * time.Second):
			close(resume)
			t.Fatal("writers did not start")
		}
	}
	close(resume)
	for range 2 {
		if err := <-result; err != nil {
			t.Fatal(err)
		}
	}
	if got, _ := os.ReadDir(dir); len(got) != 1 || got[0].Name() != "lib.jar" {
		t.Errorf("unexpected files %v", got)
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
	files := captureStdout(t, func() RuntimeFiles {
		files, err := currentRelease(t).installRuntime(root, local, fullClient)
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
	again, err := currentRelease(t).installRuntime(root, local, fullClient)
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

func checkRuntime(t *testing.T, root, local string, files RuntimeFiles) {
	version := currentRelease(t).minecraftVersion
	if files.MainClass != knotMainClass || files.MinecraftVersion != currentRelease(t).minecraftVersion {
		t.Errorf("unexpected main class or version: %+v", files)
	}
	if files.Assets != filepath.Join(root, "assets") || files.AssetIndex == "" {
		t.Errorf("assets = %q, index = %q", files.Assets, files.AssetIndex)
	}
	if _, err := os.Stat(filepath.Join(files.Assets, "indexes", files.AssetIndex+".json")); err != nil {
		t.Error(err)
	}
	if len(files.Classpath) < 20 || files.Classpath[len(files.Classpath)-1] != filepath.Join(root, "versions", version, version+".jar") {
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
	loaderVersion := currentRelease(t).loaderVersion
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

type fileState struct {
	size    int64
	mode    fs.FileMode
	modTime time.Time
}

func snapshotTree(t *testing.T, root string) map[string]fileState {
	t.Helper()
	tree := map[string]fileState{}
	err := filepath.WalkDir(root, func(path string, entry fs.DirEntry, err error) error {
		if err != nil {
			return err
		}
		info, err := entry.Info()
		if err != nil {
			return err
		}
		tree[path] = fileState{info.Size(), info.Mode(), info.ModTime()}
		return nil
	})
	if err != nil {
		t.Fatal(err)
	}
	return tree
}

func captureStdout(t *testing.T, run func() RuntimeFiles) RuntimeFiles {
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

func shortenRetries(t *testing.T) {
	original := retryDelay
	retryDelay = time.Millisecond
	t.Cleanup(func() { retryDelay = original })
}

func write(t *testing.T, path, text string) {
	t.Helper()
	if err := os.WriteFile(path, []byte(text), 0o644); err != nil {
		t.Fatal(err)
	}
}

func expectMatch(t *testing.T, path string, item item, want bool) {
	t.Helper()
	got, err := matches(path, item)
	if err != nil {
		t.Fatal(err)
	}
	if got != want {
		t.Errorf("matches = %v, want %v", got, want)
	}
}

func TestRevisedAssetIndexUsesPrivateView(t *testing.T) {
	var requests atomic.Int32
	server := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		requests.Add(1)
		io.WriteString(w, "abc")
	}))
	defer server.Close()
	local, assets := t.TempDir(), t.TempDir()
	index, _ := newItem(filepath.Join(assets, "indexes", "36.json"), server.URL+"/36.json", abcSHA1, 3)
	if err := os.MkdirAll(filepath.Dir(index.path), 0755); err != nil {
		t.Fatal(err)
	}
	if err := os.MkdirAll(filepath.Join(assets, "objects"), 0755); err != nil {
		t.Fatal(err)
	}
	write(t, index.path, "new")
	write(t, filepath.Join(assets, "objects", "sample"), "sound")
	before := snapshotTree(t, assets)
	for range 2 {
		view, path, err := resolveIndex(context.Background(), server.Client(), index, assets, local)
		if err != nil {
			t.Fatal(err)
		}
		if !strings.HasPrefix(view, local+string(os.PathSeparator)) || path != filepath.Join(view, "indexes", "36.json") {
			t.Fatalf("wrong asset view %q", view)
		}
		if data, _ := os.ReadFile(path); string(data) != "abc" {
			t.Fatal("expected pinned index")
		}
		if data, _ := os.ReadFile(filepath.Join(view, "objects", "sample")); string(data) != "sound" {
			t.Fatal("missing shared object")
		}
	}
	if !reflect.DeepEqual(before, snapshotTree(t, assets)) {
		t.Fatal("changed launcher's asset tree")
	}
	if requests.Load() != 1 {
		t.Errorf("downloaded the private index %d times", requests.Load())
	}
}
