package preview

import (
	"archive/zip"
	"bytes"
	"context"
	"encoding/binary"
	"encoding/json"
	"errors"
	"image"
	"image/color"
	"image/png"
	"math"
	"os"
	"path/filepath"
	"reflect"
	"strings"
	"testing"
)

type harness struct {
	env
	stdout   *bytes.Buffer
	resolves []bool
	execed   []string
}

// newHarness has no Java and no Minecraft files unless a test provides them.
func newHarness(t *testing.T, client string) *harness {
	h := &harness{stdout: &bytes.Buffer{}}
	h.env = env{
		stdout:   h.stdout,
		lookJava: func() (string, error) { return "", errors.New("no java") },
		resolve: func(needsJava bool) (string, string, error) {
			h.resolves = append(h.resolves, needsJava)
			if client == "" {
				return "", "", errors.New("no Minecraft")
			}
			return client, "/r/preview.jar:/mc/lib.jar:" + client, nil
		},
		exec: func(_ string, argv, _ []string) error {
			h.execed = argv
			return nil
		},
		context: func() (context.Context, context.CancelFunc) { return context.WithCancel(context.Background()) },
	}
	return h
}

func (h *harness) result(t *testing.T) map[string]any {
	t.Helper()
	var out map[string]any
	if err := json.Unmarshal(h.stdout.Bytes(), &out); err != nil {
		t.Fatalf("%v: %q", err, h.stdout)
	}
	h.stdout.Reset()
	return out
}

func zipFile(t *testing.T, path string, files map[string][]byte) {
	t.Helper()
	var buf bytes.Buffer
	w := zip.NewWriter(&buf)
	for name, data := range files {
		f, _ := w.Create(name)
		f.Write(data)
	}
	w.Close()
	if err := os.WriteFile(path, buf.Bytes(), 0o644); err != nil {
		t.Fatal(err)
	}
}

func pngBytes(img image.Image) []byte {
	var buf bytes.Buffer
	png.Encode(&buf, img)
	return buf.Bytes()
}

func readPNG(t *testing.T, path string) *image.NRGBA {
	t.Helper()
	img, err := ReadImage(path)
	if err != nil {
		t.Fatal(err)
	}
	return img
}

func TestLocalTextureNeedsNoJavaOrMinecraft(t *testing.T) {
	dir := t.TempDir()
	t.Chdir(dir)
	strip := image.NewNRGBA(image.Rect(0, 0, 2, 4))
	strip.SetNRGBA(1, 2, color.NRGBA{0x40, 0x80, 0xFF, 0x80})
	savePNG(t, "strip.png", strip)
	h := newHarness(t, "")
	if err := h.run([]string{"texture", "strip.png", "out/x.png", "--scale", "4", "--frame", "1"}); err != nil {
		t.Fatal(err)
	}
	want := `{"command":"texture","width":8,"height":8,"path":"` + filepath.Join(dir, "out", "x.png") + `"}` + "\n"
	if h.stdout.String() != want {
		t.Fatalf("got %s", h.stdout)
	}
	if h.resolves != nil {
		t.Fatal("resolved Minecraft for a local file")
	}
	if got := readPNG(t, "out/x.png").NRGBAAt(4, 3); got != (color.NRGBA{0x40, 0x80, 0xFF, 0x80}) {
		t.Fatalf("pixel %v", got)
	}
}

func TestTextureIDsReadOnlyTheClientJar(t *testing.T) {
	dir := t.TempDir()
	t.Chdir(dir)
	client := filepath.Join(dir, "client.jar")
	zipFile(t, client, map[string][]byte{
		"assets/minecraft/textures/block/stone.png": pngBytes(solid(16, 16, color.NRGBA{120, 120, 120, 255})),
		"assets/minecraft/textures/block/bad.png":   []byte("oops"),
	})
	pack := filepath.Join(dir, "pack.zip")
	zipFile(t, pack, map[string][]byte{"assets/demo/textures/item/marker.png": pngBytes(solid(2, 2, color.NRGBA{0, 255, 255, 255}))})
	h := newHarness(t, client)
	if err := h.run([]string{"--scale", "4", "texture", "block/stone", "stone.png"}); err != nil {
		t.Fatal(err)
	}
	if out := h.result(t); out["width"] != 64.0 || out["height"] != 64.0 {
		t.Fatal(out)
	}
	if err := h.run([]string{"texture", "demo:item/marker", "marker.png", "--pack", "pack.zip"}); err != nil {
		t.Fatal(err)
	}
	h.result(t)
	if got := readPNG(t, "marker.png").NRGBAAt(1, 1); got != (color.NRGBA{0, 255, 255, 255}) {
		t.Fatalf("pack pixel %v", got)
	}
	if !reflect.DeepEqual(h.resolves, []bool{false, false}) {
		t.Fatalf("resolved %v", h.resolves)
	}
	for args, message := range map[string]string{
		"texture demo:item/absent a.png --pack pack.zip": "Missing texture: demo:item/absent",
		"texture block/bad a.png":                        "Invalid texture: block/bad",
		"texture Block/Stone a.png":                      "Invalid resource ID: Block/Stone",
	} {
		if err := h.run(strings.Fields(args)); err == nil || err.Error() != message {
			t.Errorf("%s: %v", args, err)
		}
	}
}

func TestArgumentErrors(t *testing.T) {
	dir := t.TempDir()
	t.Chdir(dir)
	savePNG(t, "in.png", solid(2, 2, color.NRGBA{A: 255}))
	h := newHarness(t, "")
	for args, message := range map[string]string{
		"":                                                    helpError,
		"--scale 2":                                           helpError,
		"spin a b":                                            helpError,
		"texture in.png":                                      helpError,
		"texture in.png out.jpg":                              "Specify a .png output file",
		"texture in.png ./in.png":                             "Input and output must differ",
		"texture in.png out.png --pack missing":               "Missing pack: " + filepath.Join(dir, "missing"),
		"texture in.png out.png --scale":                      "Missing value after --scale",
		"texture in.png out.png --scale 0":                    "--scale outside 1..128",
		"texture in.png out.png --scale x":                    "Invalid --scale: x",
		"texture in.png out.png --frame 1 --frame 1":          "Duplicate --frame",
		"texture in.png out.png --size 2x2 --yaw 3":           "Unexpected option --size",
		"texture in.png out.png --frame 1":                    "Frame outside vertical strip of 2px squares",
		"effect demo:a in.png out.png --depth 0":              "--depth outside 0.05..100000.0",
		"effect demo:a in.png out.png --switch out.png":       "Input and output must differ",
		"effect demo:a in.png out.png --switch other.png":     "--switch requires --at TICK",
		"effect demo:a in.png out.png --at 3":                 "Unexpected option --at",
		"effect demo:a in.png out.png --switch o.png --at 20": "--at must be within the requested timeline",
		"effect demo:a in.png out.png --ticks 3,2":            "Expected up to 24 increasing ticks in 0..1200",
		"effect demo:a in.png out.png --backend metal":        "Invalid --backend: metal",
		"effect demo:a,Bad in.png out.png":                    "Invalid resource ID: Bad",
		"effect demo:a missing.png out.png":                   "Unreadable image: " + filepath.Join(dir, "missing.png"),
		"effect demo:a in.png out.png":                        "preview needs Java on PATH: no java",
		"check":                                               "check needs --pack DIR_OR_ZIP",
		"check extra --pack in.png":                           helpError,
	} {
		err := h.run(strings.Fields(args))
		if err == nil || !strings.HasPrefix(err.Error(), message) {
			t.Errorf("%q: got %v, want %s", args, err, message)
		}
	}
	if h.resolves != nil || h.stdout.Len() != 0 || h.execed != nil {
		t.Fatalf("did work for invalid arguments: %v %q %v", h.resolves, h.stdout, h.execed)
	}
}

func TestOtherCommandsUseTheJavaRenderer(t *testing.T) {
	h := newHarness(t, "/mc/client.jar")
	h.lookJava = func() (string, error) { return "/jdk/bin/java", nil }
	for _, args := range [][]string{
		{"world", "a.tsv", "o.png", "0", "0", "0", "0", "0"},
		{"--size", "9x9", "block", "stone", "o.png"},
		{"inspect", "./world", "1", "2", "3"},
		{"slice", "./world", "--y", "64", "--out", "o.png"},
	} {
		h.execed = nil
		if err := h.run(args); err != nil {
			t.Fatal(err)
		}
		want := append([]string{"/jdk/bin/java", "-Djava.awt.headless=true", "-Dlog4j2.configurationFile=classpath:agent-minecraft-preview-logging.xml",
			"-cp", "/r/preview.jar:/mc/lib.jar:/mc/client.jar", mainClass}, args...)
		if !reflect.DeepEqual(h.execed, want) {
			t.Fatalf("exec %q", h.execed)
		}
	}
	if !reflect.DeepEqual(h.resolves, []bool{true, true, true, true}) {
		t.Fatalf("resolved %v", h.resolves)
	}
}

func TestFlatEffectAndCheckThroughTheWorker(t *testing.T) {
	java, _ := fakeWorker(t)
	dir := t.TempDir()
	t.Chdir(dir)
	record := filepath.Join(dir, "record")
	t.Setenv("FAKE_RECORD", record)
	scratch := t.TempDir()
	t.Setenv("TMPDIR", scratch)
	savePNG(t, "in.png", solid(4, 2, color.NRGBA{1, 2, 3, 255}))
	savePNG(t, "after.png", solid(4, 2, color.NRGBA{9, 9, 9, 255}))
	savePNG(t, "small.png", solid(2, 2, color.NRGBA{9, 9, 9, 255}))
	os.Mkdir("pack", 0o755)
	h := newHarness(t, "/mc/client.jar")
	h.lookJava = func() (string, error) { return java, nil }

	err := h.run([]string{"effect", "demo:a,b", "in.png", "out/sheet.png", "--pack", "pack", "--ticks", "0,2,6",
		"--switch", "after.png", "--at", "4", "--depth", "2", "--start", "7", "--backend", "opengl"})
	if err != nil {
		t.Fatal(err)
	}
	want := `{"command":"effect","backend":"opengl","effects":["demo:a"],"ticks":[0,2,6],"width":12,"height":30,"path":"` +
		filepath.Join(dir, "out", "sheet.png") + `"}` + "\n"
	if h.stdout.String() != want {
		t.Fatalf("got %s", h.stdout)
	}
	h.stdout.Reset()
	args, _ := os.ReadFile(filepath.Join(record, "args"))
	lines := strings.Split(strings.TrimSpace(string(args)), "\n")
	if got := lines[len(lines)-9:]; !reflect.DeepEqual(got, []string{"opengl", "/mc/client.jar",
		filepath.Join(dir, "pack"), "demo:a,minecraft:b", "4", "2", "0,2,6", "7", "4"}) {
		t.Fatalf("worker args %q", got)
	}
	if !strings.Contains(string(args), "/r/preview.jar:/mc/lib.jar:/mc/client.jar") {
		t.Fatal("worker classpath", string(args))
	}
	changed, _ := os.ReadFile(filepath.Join(record, "changed.rgba"))
	depth, _ := os.ReadFile(filepath.Join(record, "input.depth"))
	if len(changed) != 32 || changed[0] != 9 || math.Float32frombits(binary.LittleEndian.Uint32(depth)) != float32(0.05/2) {
		t.Fatalf("scene buffers %v %v", changed, depth)
	}
	if !reflect.DeepEqual(h.resolves, []bool{true}) {
		t.Fatalf("resolved %v", h.resolves)
	}

	if err := h.run([]string{"effect", "demo:a", "in.png", "one.png"}); err != nil {
		t.Fatal(err)
	}
	if out := h.result(t); out["width"] != 4.0 || !reflect.DeepEqual(out["ticks"], []any{10.0}) || out["backend"] != "vulkan" {
		t.Fatal(out)
	}
	if err := h.run([]string{"effect", "demo:a", "in.png", "x.png", "--switch", "small.png", "--at", "1"}); err == nil ||
		err.Error() != "Both frames must have the same dimensions" {
		t.Fatal(err)
	}

	client := filepath.Join(dir, "client.jar")
	zipFile(t, client, nil)
	h = newHarness(t, client)
	h.lookJava = func() (string, error) { return java, nil }
	if err := h.run([]string{"check", "--pack", "pack"}); err != nil {
		t.Fatal(err)
	}
	if h.stdout.String() != `{"command":"check","check":{"backend":"fake","effects":["demo:a"],"items":1,"warnings":["w"]}}`+"\n" {
		t.Fatalf("check %s", h.stdout)
	}
	h.stdout.Reset()
	args, _ = os.ReadFile(filepath.Join(record, "args"))
	if !strings.HasSuffix(string(args), "\ncheck\n0\n0\n\n0\n-1\n") {
		t.Fatalf("check args %q", args)
	}

	t.Setenv("FAKE_FAIL", "1")
	err = h.run([]string{"effect", "demo:missing", "in.png", "missing.png"})
	if err == nil || !strings.Contains(err.Error(), "demo:missing") {
		t.Fatal(err)
	}
	if _, err := os.Stat("missing.png"); !os.IsNotExist(err) {
		t.Fatal("wrote output for a failed effect")
	}
	if leftovers, _ := os.ReadDir(scratch); len(leftovers) > 0 {
		t.Fatalf("left scratch files %v", leftovers)
	}
}

func TestReferenceAndCodecFailuresAreReportedTogether(t *testing.T) {
	dir := t.TempDir()
	client := filepath.Join(dir, "client.jar")
	zipFile(t, client, nil)
	pack := filepath.Join(dir, "pack.zip")
	zipFile(t, pack, map[string][]byte{
		"assets/demo/models/item/missing.json": []byte(`{"parent":"demo:item/absent"}`),
	})
	job := EffectJob{Dir: dir, Pack: pack, ClientJar: client}
	_, err := checkReferences(job, nil, errors.New("bad shader"))
	if err == nil || !strings.Contains(err.Error(), "bad shader") || !strings.Contains(err.Error(), "demo:item/absent") {
		t.Fatalf("combined check: %v", err)
	}
}
