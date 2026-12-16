package preview

import (
	"context"
	"image/color"
	"os"
	"path/filepath"
	"reflect"
	"strings"
	"testing"
	"time"

	"github.com/n1ckoates/agent-minecraft/cli/internal/preview/pictures"
)

// fakeJava stands in for the EffectLab worker. It records its arguments and environment in
// FAKE_RECORD, then fails, hangs, or writes FAKE_FRAME for every tick and an info.json.
const fakeJava = `#!/bin/sh
for a; do prev3=$prev2; prev2=$prev1; prev1=$a; done
if [ -n "$FAKE_RECORD" ]; then
  mkdir -p "$FAKE_RECORD"
  printf '%s\n' "$@" > "$FAKE_RECORD/args"
  printf '%s\n' "$SDL_MAC_BACKGROUND_APP" "$(pwd -P)" > "$FAKE_RECORD/env"
  cp input.rgba input.depth changed.rgba changed.depth "$FAKE_RECORD/" 2>/dev/null
fi
echo "starting worker"
if [ -n "$FAKE_FAIL" ]; then echo "noise"; echo "FAILED demo:missing: Missing or invalid post effect"; exit 1; fi
if [ -n "$FAKE_SLEEP" ]; then exec sleep 30; fi
if [ -n "$FAKE_SILENT" ]; then exit 0; fi
for t in $(echo "$prev3" | tr , ' '); do cp "$FAKE_FRAME" "$t.png"; done
echo '{"backend":"fake","effects":["demo:a"],"items":1,"warnings":["w"]}' > info.json
`

func fakeWorker(t *testing.T) (java, frame string) {
	t.Helper()
	dir := t.TempDir()
	java = filepath.Join(dir, "java")
	if err := os.WriteFile(java, []byte(fakeJava), 0o755); err != nil {
		t.Fatal(err)
	}
	frame = filepath.Join(dir, "frame.png")
	savePNG(t, frame, solid(4, 2, color.NRGBA{10, 20, 30, 255}))
	t.Setenv("FAKE_FRAME", frame)
	return java, frame
}

func TestWorkerCommand(t *testing.T) {
	job := EffectJob{Java: "/jdk/java", Classpath: "a.jar:b.jar", ClientJar: "/mc/client.jar", Backend: "opengl",
		Chain: "demo:a,demo:b", Width: 4, Height: 2, Ticks: []int{0, 5}, Start: 100, Swap: 3}
	tail := []string{"-Dapple.awt.UIElement=true", "--enable-native-access=ALL-UNNAMED", "-cp", "a.jar:b.jar", workerClass,
		"opengl", "/mc/client.jar", "-", "demo:a,demo:b", "4", "2", "0,5", "100", "3"}
	if got := job.command("linux"); !reflect.DeepEqual(got, append([]string{"/jdk/java"}, tail...)) {
		t.Fatalf("linux %q", got)
	}
	// The GPU backend has to own the main thread on macOS.
	if got := job.command("darwin"); !reflect.DeepEqual(got, append([]string{"/jdk/java", "-XstartOnFirstThread"}, tail...)) {
		t.Fatalf("darwin %q", got)
	}
	job.Pack = "/packs/demo.zip"
	if got := job.command("linux"); got[8] != "/packs/demo.zip" {
		t.Fatalf("pack %q", got)
	}
}

func TestRunEffectsReportsLogsAndTimeouts(t *testing.T) {
	java, _ := fakeWorker(t)
	record := filepath.Join(t.TempDir(), "record")
	t.Setenv("FAKE_RECORD", record)
	job := func() EffectJob {
		return EffectJob{Java: java, Classpath: "cp", ClientJar: "/client.jar", Backend: "vulkan", Dir: t.TempDir(),
			Chain: "demo:a", Width: 4, Height: 2, Ticks: []int{0, 3}, Swap: -1}
	}
	ok := job()
	info, err := RunEffects(context.Background(), ok)
	if err != nil {
		t.Fatal(err)
	}
	if string(info.Effects) != `["demo:a"]` || !strings.Contains(string(info.Raw), `"items":1`) {
		t.Fatalf("info %s %s", info.Effects, info.Raw)
	}
	env, _ := os.ReadFile(filepath.Join(record, "env"))
	dir, _ := filepath.EvalSymlinks(ok.Dir)
	if string(env) != "1\n"+dir+"\n" {
		t.Fatalf("worker environment %q", env)
	}
	if log, _ := os.ReadFile(filepath.Join(ok.Dir, "worker.log")); !strings.Contains(string(log), "starting worker") {
		t.Fatalf("log %q", log)
	}
	picture, err := pictures.EffectPicture(ok.Dir, ok.Ticks, 4, 2)
	if err != nil || picture.Bounds().Dx() != 8 || picture.Bounds().Dy() != 2+28 {
		t.Fatal("contact sheet", err)
	}
	if single, err := pictures.EffectPicture(ok.Dir, []int{3}, 4, 2); err != nil || single.Bounds().Dx() != 4 {
		t.Fatal("single frame", err)
	}

	t.Setenv("FAKE_FAIL", "1")
	_, err = RunEffects(context.Background(), job())
	if err == nil || err.Error() != "Shader worker failed (vulkan)\nFAILED demo:missing: Missing or invalid post effect" {
		t.Fatalf("failure %v", err)
	}
	t.Setenv("FAKE_FAIL", "")

	t.Setenv("FAKE_SILENT", "1")
	_, err = RunEffects(context.Background(), job())
	if err == nil || !strings.HasSuffix(err.Error(), "\nstarting worker") {
		t.Fatalf("missing report %v", err)
	}
	t.Setenv("FAKE_SILENT", "")

	t.Setenv("FAKE_SLEEP", "1")
	slow := job()
	slow.Timeout = 200 * time.Millisecond
	started := time.Now()
	if _, err = RunEffects(context.Background(), slow); err == nil || err.Error() != "Shader worker timed out" {
		t.Fatalf("timeout %v", err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	time.AfterFunc(200*time.Millisecond, cancel)
	if _, err = RunEffects(ctx, job()); err == nil || !strings.Contains(err.Error(), "stopped") {
		t.Fatalf("cancel %v", err)
	}
	if time.Since(started) > 10*time.Second {
		t.Fatal("worker outlived its deadline")
	}
}

func TestRunEffectsValidatesJobs(t *testing.T) {
	base := EffectJob{Java: "java", Backend: "vulkan", Dir: t.TempDir(), Chain: "demo:a", Width: 4, Height: 2, Ticks: []int{1}, Swap: -1}
	for name, change := range map[string]func(*EffectJob){
		"relative dir":  func(j *EffectJob) { j.Dir = "scratch" },
		"relative pack": func(j *EffectJob) { j.Pack = "pack.zip" },
		"backend":       func(j *EffectJob) { j.Backend = "metal" },
		"no chain":      func(j *EffectJob) { j.Chain = "" },
		"size":          func(j *EffectJob) { j.Width = 0 },
		"ticks":         func(j *EffectJob) { j.Ticks = []int{2, 1} },
		"swap":          func(j *EffectJob) { j.Swap = 5 },
	} {
		job := base
		change(&job)
		if _, err := RunEffects(context.Background(), job); err == nil {
			t.Errorf("accepted %s", name)
		}
	}
}

func TestParseTicks(t *testing.T) {
	if got, err := ParseTicks("0,1,45"); err != nil || !reflect.DeepEqual(got, []int{0, 1, 45}) {
		t.Fatal(got, err)
	}
	long := strings.Repeat("1,", 24) + "1"
	for _, bad := range []string{"10,9", "-1", "2,2", "1201", "3,", "", "a", long} {
		if _, err := ParseTicks(bad); err == nil {
			t.Errorf("accepted %q", bad)
		}
	}
}
