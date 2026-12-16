package minecraft

import (
	"context"
	"errors"
	"io"
	"io/fs"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"reflect"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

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

func TestLauncherCache(t *testing.T) {
	root := filepath.Join(t.TempDir(), "Launcher Folder")
	target := item{path: filepath.Join(root, "versions", "1", "1.jar"), sha1: abcSHA1, size: 3}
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
	source := filepath.Join(t.TempDir(), "client.jar")
	write(t, source, "abc")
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
