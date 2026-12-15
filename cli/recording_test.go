package main

import (
	"bytes"
	"image/png"
	"os"
	"os/exec"
	"path/filepath"
	"reflect"
	"testing"
)

func TestRecordArgsFormatsAndFrameRate(t *testing.T) {
	t.Setenv("AGENT_MINECRAFT_FFMPEG", "/usr/bin/true")
	dir := t.TempDir()
	out := filepath.Join(dir, "clips", "intro.mp4")

	got, err := recordArgs([]string{"record", "start", out}, dir)
	if err != nil {
		t.Fatal(err)
	}
	if want := []string{"record", "start", out, "30", "false"}; !reflect.DeepEqual(got, want) {
		t.Fatalf("got %q, want %q", got, want)
	}
	if _, err := os.Stat(filepath.Dir(out)); err != nil {
		t.Fatal("parent directory was not created")
	}

	webm := filepath.Join(dir, "intro.webm")
	got, err = recordArgs([]string{"record", "start", webm, "--contact-sheet", "--fps", "60"}, dir)
	if err != nil {
		t.Fatal(err)
	}
	if want := []string{"record", "start", webm, "60", "true"}; !reflect.DeepEqual(got, want) {
		t.Fatalf("got %q, want %q", got, want)
	}

	for _, rate := range []string{"0", "-1", "61", "abc"} {
		if _, err := recordArgs([]string{"record", "start", out, "--fps", rate}, dir); err == nil {
			t.Errorf("FPS %q accepted", rate)
		}
	}
	for _, args := range [][]string{
		{"record", "start", "intro.png"},
		{"record", "start"},
		{"record", "start", out, "--fps"},
		{"record", "start", out, "--loud"},
		{"record", "pause", out},
		{"record", "stop", "extra"},
	} {
		if _, err := recordArgs(args, dir); err == nil {
			t.Errorf("%q accepted", args)
		}
	}
}

func TestRecordArgsRelativeAndStop(t *testing.T) {
	t.Setenv("AGENT_MINECRAFT_FFMPEG", "/usr/bin/true")
	dir := t.TempDir()
	t.Chdir(dir)
	got, err := recordArgs([]string{"record", "start", "a/../b.mp4"}, dir)
	if err != nil {
		t.Fatal(err)
	}
	wd, _ := os.Getwd()
	if got[2] != filepath.Join(wd, "b.mp4") {
		t.Fatalf("output %q is not absolute and clean", got[2])
	}
	got, err = recordArgs([]string{"record", "stop"}, dir)
	if err != nil || !reflect.DeepEqual(got, []string{"record", "stop"}) {
		t.Fatalf("stop: %q %v", got, err)
	}
}

func TestRecordArgsRejectsBrokenFFmpegAndDirectories(t *testing.T) {
	dir := t.TempDir()
	t.Setenv("AGENT_MINECRAFT_FFMPEG", "/usr/bin/false")
	if _, err := recordArgs([]string{"record", "start", filepath.Join(dir, "x.mp4")}, dir); err == nil {
		t.Error("failing FFmpeg accepted")
	}
	t.Setenv("AGENT_MINECRAFT_FFMPEG", "/usr/bin/true")
	os.Mkdir(filepath.Join(dir, "d.mp4"), 0o755)
	if _, err := recordArgs([]string{"record", "start", filepath.Join(dir, "d.mp4")}, dir); err == nil {
		t.Error("directory destination accepted")
	}
}

func TestFFmpegResolution(t *testing.T) {
	root := t.TempDir()
	t.Setenv("AGENT_MINECRAFT_FFMPEG", "")
	if got := ffmpeg(root); got != "ffmpeg" {
		t.Errorf("fallback %q", got)
	}
	cached := filepath.Join(root, ".runtime", "bin", "ffmpeg")
	os.MkdirAll(filepath.Dir(cached), 0o755)
	os.WriteFile(cached, nil, 0o644)
	if got := ffmpeg(root); got != "ffmpeg" {
		t.Errorf("non-executable cache used: %q", got)
	}
	os.Chmod(cached, 0o755)
	if got := ffmpeg(root); got != cached {
		t.Errorf("cache %q", got)
	}
	t.Setenv("AGENT_MINECRAFT_FFMPEG", "  ")
	if got := ffmpeg(root); got != cached {
		t.Errorf("blank override used: %q", got)
	}
	t.Chdir(root)
	t.Setenv("AGENT_MINECRAFT_FFMPEG", "tools/ff")
	wd, _ := os.Getwd()
	if got := ffmpeg(root); got != filepath.Join(wd, "tools", "ff") {
		t.Errorf("override %q", got)
	}
}

func TestContactSheetKeepsSmallBrightChangesAndIgnoresNoise(t *testing.T) {
	var sheet contactSheet
	frame := make([]byte, tileW*tileH*3)
	sheet.accept(0, frame)
	fill(frame, 9)
	sheet.accept(0.125, frame)
	if len(sheet.tiles) != 1 {
		t.Fatalf("noise kept: %d tiles", len(sheet.tiles))
	}
	fill(frame[:len(frame)/100], 230)
	sheet.accept(0.25, frame)
	if len(sheet.tiles) != 2 {
		t.Fatalf("bright change dropped: %d tiles", len(sheet.tiles))
	}
	for i := 1; i < 25; i++ {
		fill(frame, byte(i%2*255))
		sheet.accept(float64(i), frame)
	}
	if len(sheet.tiles) != maxTiles {
		t.Fatalf("%d tiles", len(sheet.tiles))
	}
	if sheet.tiles[0].time != 0 || sheet.tiles[maxTiles-1].time != 24 {
		t.Fatal("first or latest tile pruned")
	}
}

func TestFinishRecordingValidatesAndMoves(t *testing.T) {
	session, outDir := t.TempDir(), t.TempDir()
	dest := filepath.Join(outDir, "clip.mp4")
	for _, bad := range []map[string]any{
		{"path": dest, "file": "../video-1.mp4", "contactSheet": false},
		{"path": dest, "file": "video-1.webm", "contactSheet": false},
		{"path": "clip.mp4", "file": "video-1.mp4", "contactSheet": false},
		{"path": dest, "contactSheet": false},
		{"file": "video-1.mp4", "contactSheet": false},
	} {
		if err := finishRecording(bad, session, session); err == nil {
			t.Errorf("%v accepted", bad)
		}
	}

	os.WriteFile(filepath.Join(session, "video-7.mp4"), []byte("new"), 0o644)
	os.WriteFile(dest, []byte("old"), 0o644)
	result := map[string]any{"path": dest, "file": "video-7.mp4", "contactSheet": false, "fps": 30.0}
	if err := finishRecording(result, session, session); err != nil {
		t.Fatal(err)
	}
	if data, _ := os.ReadFile(dest); string(data) != "new" {
		t.Fatalf("destination holds %q", data)
	}
	if want := map[string]any{"path": dest, "fps": 30.0}; !reflect.DeepEqual(result, want) {
		t.Fatalf("result %v", result)
	}
}

func TestFinishRecordingWritesContactSheet(t *testing.T) {
	// Prefer the checkout's cached runtime FFmpeg, as the CLI does.
	binary, err := exec.LookPath(ffmpeg(".."))
	if err != nil {
		t.Skip("ffmpeg not installed")
	}
	t.Setenv("AGENT_MINECRAFT_FFMPEG", binary)
	session, outDir := t.TempDir(), t.TempDir()
	video := filepath.Join(session, "video-1.webm")
	var stderr bytes.Buffer
	cmd := exec.Command(binary, "-nostdin", "-loglevel", "error", "-f", "lavfi",
		"-i", "testsrc2=size=640x360:rate=30:duration=3", "-c:v", "libvpx-vp9", "-deadline", "realtime", video)
	cmd.Stderr = &stderr
	if err := cmd.Run(); err != nil {
		t.Skipf("cannot encode sample video: %v %s", err, stderr.String())
	}
	dest := filepath.Join(outDir, "run.webm")
	result := map[string]any{"path": dest, "file": "video-1.webm", "contactSheet": true, "fps": 30.0}
	if err := finishRecording(result, session, session); err != nil {
		t.Fatal(err)
	}
	sheet := filepath.Join(outDir, "run-contact.png")
	if result["contactSheet"] != sheet {
		t.Fatalf("contactSheet %v", result["contactSheet"])
	}
	count, _ := result["thumbnails"].(int)
	if count < 2 || count > maxTiles {
		t.Fatalf("thumbnails %v", result["thumbnails"])
	}
	f, err := os.Open(sheet)
	if err != nil {
		t.Fatal(err)
	}
	defer f.Close()
	img, err := png.Decode(f)
	if err != nil {
		t.Fatal(err)
	}
	columns := min(3, count)
	rows := (count + columns - 1) / columns
	if b := img.Bounds(); b.Dx() != columns*tileW || b.Dy() != rows*(tileH+captionHeight) {
		t.Fatalf("sheet %v for %d tiles", b, count)
	}
	if testing.Verbose() {
		t.Logf("contact sheet: %s (%d tiles)", sheet, count)
	}
}

func TestFinishRecordingReportsSheetFailureAfterSaving(t *testing.T) {
	t.Setenv("AGENT_MINECRAFT_FFMPEG", "/usr/bin/false")
	session, outDir := t.TempDir(), t.TempDir()
	os.WriteFile(filepath.Join(session, "video-1.mp4"), []byte("x"), 0o644)
	dest := filepath.Join(outDir, "a.mp4")
	err := finishRecording(map[string]any{"path": dest, "file": "video-1.mp4", "contactSheet": true, "fps": 30.0}, session, session)
	if err == nil {
		t.Fatal("failure not reported")
	}
	if _, statErr := os.Stat(dest); statErr != nil {
		t.Fatal("video not saved before sheet failure")
	}
}

func fill(b []byte, v byte) {
	for i := range b {
		b[i] = v
	}
}
