package integration

import (
	"archive/zip"
	"bytes"
	"encoding/json"
	"image"
	"os"
	"path/filepath"
	"reflect"
	"slices"
	"strings"
	"testing"
)

func TestVersion(t *testing.T) {
	t.Parallel()
	dir := workspace(t)
	data, err := os.ReadFile(filepath.Join("..", "..", "package.json"))
	if err != nil {
		t.Fatal(err)
	}
	var pkg struct {
		Version   string
		Minecraft struct {
			Version      string
			Java         int
			FabricLoader struct{ Version string }
		}
	}
	if err := json.Unmarshal(data, &pkg); err != nil {
		t.Fatal(err)
	}
	want := map[string]any{
		"tool": "agent-minecraft", "version": pkg.Version, "minecraft": pkg.Minecraft.Version,
		"java": pkg.Minecraft.Java, "fabricLoader": pkg.Minecraft.FabricLoader.Version,
	}
	for _, args := range [][]string{{"--version"}, {"preview", "--version"}} {
		got := ok(t, dir, args...)
		expect(t, got, want)
		if len(got) != len(want) {
			t.Errorf("%v: unexpected fields %v", args, keys(got))
		}
	}
}

func TestPreviewHelp(t *testing.T) {
	t.Parallel()
	dir := workspace(t)
	for _, args := range [][]string{{"preview"}, {"preview", "--help"}, {"preview", "help"}, {"preview", "block", "--help"}} {
		r := cli(t, dir, args...)
		if r.code != 0 || len(r.stderr) != 0 || !bytes.HasPrefix(r.stdout, []byte("agent-minecraft preview")) {
			t.Fatalf("expected help\n%s", r)
		}
		for _, command := range []string{"world", "block", "item", "model", "texture", "effect", "check", "inspect", "slice"} {
			if !bytes.Contains(r.stdout, []byte("\n  "+command+" ")) {
				t.Errorf("%v: help does not describe %s", args, command)
			}
		}
	}
}

// Textures are scaled with nearest-neighbour sampling, so every pixel is exact.
func TestTexture(t *testing.T) {
	t.Parallel()
	// Relative paths resolve against a working directory containing spaces.
	dir := filepath.Join(workspace(t), "a dir")
	if err := writePack(filepath.Join(dir, "pack")); err != nil {
		t.Fatal(err)
	}
	want := map[string]any{"command": "texture", "width": 16, "height": 16,
		"path": filepath.Join(dir, "out", "nested", "checker.png")}
	got := ok(t, dir, "preview", "texture", "fixture:block/checker", "out/nested/checker.png", "--pack", "pack", "--scale", "4")
	expect(t, got, want)
	if len(got) != len(want) {
		t.Errorf("unexpected fields %v", keys(got))
	}
	img := readPNG(t, filepath.Join(dir, "out", "nested", "checker.png"))
	for y := 0; y < 16; y++ {
		for x := 0; x < 16; x++ {
			if c, w := img.NRGBAAt(x, y), checker[y/4][x/4]; c != w && !(c.A == 0 && w.A == 0) {
				t.Fatalf("pixel %d,%d is %v, want %v", x, y, c, w)
			}
		}
	}

	t.Run("frame", func(t *testing.T) {
		got := ok(t, dir, "preview", "texture", "fixture:block/strip", "frame.png", "--pack", "pack", "--frame", "2")
		expect(t, got, map[string]any{"width": 4, "height": 4, "path": filepath.Join(dir, "frame.png")})
		img := readPNG(t, filepath.Join(dir, "frame.png"))
		for i, c := range img.Pix {
			if want := []uint8{frames[2].R, frames[2].G, frames[2].B, 255}[i%4]; c != want {
				t.Fatalf("frame 2 has %v, want %v", img.Pix[i-i%4:i-i%4+4], frames[2])
			}
		}
	})

	t.Run("file", func(t *testing.T) {
		source := filepath.Join("pack", "assets", "fixture", "textures", "item", "widget.png")
		got := ok(t, dir, "preview", "texture", source, "widget.png", "--scale", "2")
		expect(t, got, map[string]any{"width": 32, "height": 32, "path": filepath.Join(dir, "widget.png")})
		in, out := readPNG(t, filepath.Join(dir, source)), readPNG(t, filepath.Join(dir, "widget.png"))
		for y := 0; y < 32; y++ {
			for x := 0; x < 32; x++ {
				if a, b := in.NRGBAAt(x/2, y/2), out.NRGBAAt(x, y); a != b && !(a.A == 0 && b.A == 0) {
					t.Fatalf("pixel %d,%d is %v, want %v", x, y, b, a)
				}
			}
		}
	})

	t.Run("zip", func(t *testing.T) {
		zipPack(t, filepath.Join(dir, "pack"), filepath.Join(dir, "pack.zip"))
		ok(t, dir, "preview", "texture", "fixture:block/checker", "zipped.png", "--pack", "pack.zip", "--scale", "4")
		if a, b := readPNG(t, filepath.Join(dir, "zipped.png")), img; !bytes.Equal(a.Pix, b.Pix) {
			t.Error("zipped pack renders differently from the directory pack")
		}
	})

	// Only the requested outputs are written to the working directory.
	var outputs []string
	for _, f := range files(t, dir) {
		if !strings.HasPrefix(f, "pack/") {
			outputs = append(outputs, f)
		}
	}
	slices.Sort(outputs)
	if want := []string{"frame.png", "out/nested/checker.png", "pack.zip", "widget.png", "zipped.png"}; !reflect.DeepEqual(outputs, want) {
		t.Errorf("working directory has %v, want %v", outputs, want)
	}
}

func TestBlock(t *testing.T) {
	t.Parallel()
	dir := workspace(t)
	r := cli(t, dir, "preview", "block", "stone", "stone.png", "--pack", "pack", "--size", "128x128")
	if r.code != 0 {
		t.Fatalf("expected success\n%s", r)
	}
	got := object(t, r, r.stdout)
	expect(t, got, map[string]any{"command": "block", "states": 1, "props": 0,
		"width": 128, "height": 128, "path": filepath.Join(dir, "stone.png")})
	progressOnly(t, r)
	img := readPNG(t, filepath.Join(dir, "stone.png"))
	matchGolden(t, "block-stone", img)
	// The default camera sees the top, south and east faces.
	colours(t, img, map[image.Point]string{
		{64, 30}: "red", {40, 80}: "green", {95, 70}: "blue",
	})

	// Rendering is deterministic.
	ok(t, dir, "preview", "block", "minecraft:stone", "again.png", "--pack", "pack", "--size", "128x128")
	if !bytes.Equal(readPNG(t, filepath.Join(dir, "again.png")).Pix, img.Pix) {
		t.Error("a second render of the same block differs")
	}

	got = ok(t, dir, "preview", "block", "gold_block", "gold.png", "--pack", "pack", "--size", "64x48", "--yaw", "0", "--pitch", "0")
	expect(t, got, map[string]any{"width": 64, "height": 48})
	gold := readPNG(t, filepath.Join(dir, "gold.png"))
	matchGolden(t, "block-gold-front", gold)
	colours(t, gold, map[image.Point]string{{32, 24}: "yellow"})
}

func TestItemAndModel(t *testing.T) {
	t.Parallel()
	dir := workspace(t)
	got := ok(t, dir, "preview", "item", "fixture:widget", "widget.png", "--pack", "pack", "--view", "gui", "--size", "64x64")
	expect(t, got, map[string]any{"command": "item", "width": 64, "height": 64, "path": filepath.Join(dir, "widget.png")})
	img := readPNG(t, filepath.Join(dir, "widget.png"))
	matchGolden(t, "item-widget-gui", img)
	// The orange corner stays at the top left in the GUI.
	colours(t, img, map[image.Point]string{{32, 32}: "cyan", {22, 22}: "orange", {41, 41}: "cyan"})

	got = ok(t, dir, "preview", "item", "fixture:widget", "default.png", "--pack", "pack")
	expect(t, got, map[string]any{"width": 512, "height": 512})

	got = ok(t, dir, "preview", "model", "fixture:block/swatch", "model.png", "--pack", "pack", "--size", "64x64")
	expect(t, got, map[string]any{"command": "model", "width": 64, "height": 64, "path": filepath.Join(dir, "model.png")})
	model := readPNG(t, filepath.Join(dir, "model.png"))
	matchGolden(t, "model-swatch", model)
	colours(t, model, map[image.Point]string{{36, 12}: "red", {14, 36}: "blue", {44, 40}: "grey"})
}

func TestWorld(t *testing.T) {
	t.Parallel()
	dir := workspace(t)
	r := cli(t, dir, "preview", "world", "world.tsv", "renders/world.png", "0", "4", "4", "180", "40",
		"--pack", "pack", "--size", "160x100", "--time", "day")
	if r.code != 0 {
		t.Fatalf("expected success\n%s", r)
	}
	expect(t, object(t, r, r.stdout), map[string]any{"command": "world", "states": 2, "props": 0,
		"width": 160, "height": 100, "path": filepath.Join(dir, "renders", "world.png")})
	progressOnly(t, r)
	img := readPNG(t, filepath.Join(dir, "renders", "world.png"))
	matchGolden(t, "world-day", img)
	colours(t, img, map[image.Point]string{{90, 40}: "yellow", {50, 70}: "red", {90, 97}: "green"})

	// --feet raises the eye by 1.62 blocks.
	ok(t, dir, "preview", "world", "world.tsv", "feet.png", "0", "2.38", "4", "180", "40",
		"--pack", "pack", "--size", "160x100", "--time", "day", "--feet")
	if !bytes.Equal(readPNG(t, filepath.Join(dir, "feet.png")).Pix, img.Pix) {
		t.Error("--feet does not match the equivalent eye position")
	}
}

func TestWorldViews(t *testing.T) {
	t.Parallel()
	dir := workspace(t)
	views := `[
  {"name": "top", "position": [0, 6, 0], "yaw": 0, "pitch": 90, "size": "64x64", "time": "day"},
  {"name": "front", "position": [0, 2, 4], "yaw": 180, "pitch": 10, "size": "80x50", "fullbright": true}
]`
	if err := writeFile(filepath.Join(dir, "views.json"), []byte(views)); err != nil {
		t.Fatal(err)
	}
	r := cli(t, dir, "preview", "world", "world.tsv", "--views", "views.json", "--out", "shots", "--pack", "pack", "--contact-sheet")
	if r.code != 0 {
		t.Fatalf("expected success\n%s", r)
	}
	progressOnly(t, r)
	shots := filepath.Join(dir, "shots")
	want := map[string]any{
		"command": "world", "reads": 1, "states": 2, "failed": 0,
		"views": []any{
			map[string]any{"name": "top", "path": filepath.Join(shots, "top.png"), "width": 64, "height": 64},
			map[string]any{"name": "front", "path": filepath.Join(shots, "front.png"), "width": 80, "height": 50},
		},
		"sheet": filepath.Join(shots, "contact-sheet.png"),
	}
	got := object(t, r, r.stdout)
	expect(t, got, want)
	if len(got) != len(want) {
		t.Errorf("unexpected fields %v", keys(got))
	}
	top := readPNG(t, filepath.Join(shots, "top.png"))
	matchGolden(t, "views-top", top)
	colours(t, top, map[image.Point]string{{26, 26}: "yellow", {10, 45}: "red", {45, 10}: "red"})
	matchGolden(t, "views-front", readPNG(t, filepath.Join(shots, "front.png")))
	// The sheet's labels use platform fonts, so only check that it decodes.
	readPNG(t, filepath.Join(shots, "contact-sheet.png"))
	if f := files(t, shots); !reflect.DeepEqual(f, []string{"contact-sheet.png", "front.png", "top.png"}) {
		t.Errorf("shots contains %v", f)
	}
}

func TestInspect(t *testing.T) {
	t.Parallel()
	dir := workspace(t)
	input := filepath.Join(dir, "world.tsv")
	for _, tc := range []struct {
		x, y, z string
		want    map[string]any
	}{
		{"0", "1", "0", map[string]any{"status": "block", "state": "minecraft:gold_block", "block": "minecraft:gold_block", "properties": map[string]any{}}},
		{"-2", "0", "2", map[string]any{"status": "block", "state": "minecraft:stone", "block": "minecraft:stone", "properties": map[string]any{}}},
		{"5", "5", "5", map[string]any{"status": "air", "state": "minecraft:air", "block": "minecraft:air", "properties": map[string]any{}, "note": "not listed in the TSV, so treated as air"}},
	} {
		got := ok(t, dir, "preview", "inspect", "world.tsv", tc.x, tc.y, tc.z)
		tc.want["command"], tc.want["input"] = "inspect", input
		tc.want["x"], tc.want["y"], tc.want["z"] = json.Number(tc.x), json.Number(tc.y), json.Number(tc.z)
		expect(t, got, tc.want)
		if len(got) != len(tc.want) {
			t.Errorf("%s %s %s: unexpected fields %v", tc.x, tc.y, tc.z, keys(got))
		}
	}

	if err := writeFile(filepath.Join(dir, "stairs.tsv"), []byte("1\t2\t3\tminecraft:oak_stairs[half=top,facing=east]\n")); err != nil {
		t.Fatal(err)
	}
	got := ok(t, dir, "preview", "inspect", "stairs.tsv", "1", "2", "3")
	expect(t, got, map[string]any{"block": "minecraft:oak_stairs", "state": "minecraft:oak_stairs[facing=east,half=top,shape=straight,waterlogged=false]",
		"properties": map[string]any{"facing": "east", "half": "top", "shape": "straight", "waterlogged": "false"}})
}

func TestSlice(t *testing.T) {
	t.Parallel()
	dir := workspace(t)
	got := ok(t, dir, "preview", "slice", "world.tsv", "--y", "0", "--center", "0,0", "--radius", "3", "--out", "plans/y0.png", "--pack", "pack", "--scale", "8")
	want := map[string]any{
		"command": "slice", "input": filepath.Join(dir, "world.tsv"), "output": filepath.Join(dir, "plans", "y0.png"),
		"width": 380, "height": 150, "y": 0, "depth": 8, "scale": 8,
		"bounds": map[string]any{"from": "-3,-3", "to": "3,3"},
		"plot":   "north up, east right; plot origin at 52,46 px", "coordinates": "export-local", "states": 1,
		"columns": map[string]any{"cut": 25, "below": 0, "empty": 24, "absent": 0},
		"layer":   map[string]any{"minecraft:stone": 25},
	}
	expect(t, got, want)
	if len(got) != len(want) {
		t.Errorf("unexpected fields %v", keys(got))
	}
	// Labels use platform fonts, so check the plot cells rather than a golden.
	img := readPNG(t, filepath.Join(dir, "plans", "y0.png"))
	if img.Rect.Dx() != 380 || img.Rect.Dy() != 150 {
		t.Fatalf("plan is %v", img.Rect)
	}
	cell := func(x, z int) image.Point { return image.Pt(52+(x+3)*8+4, 46+(z+3)*8+4) }
	for z := -3; z <= 3; z++ {
		for x := -3; x <= 3; x++ {
			c := nearest(img.NRGBAAt(cell(x, z).X, cell(x, z).Y))
			if inside := max(x, -x, z, -z) <= 2; inside != (c == "red") {
				t.Errorf("cell %d,%d is %q", x, z, c)
			}
		}
	}

	got = ok(t, dir, "preview", "slice", "world.tsv", "--y", "1", "--from", "-2,-2", "--to", "2,2", "--out", "y1.png", "--pack", "pack", "--scale", "4")
	expect(t, got, map[string]any{"width": 380, "height": 114, "states": 2,
		"columns": map[string]any{"cut": 1, "below": 24, "empty": 0, "absent": 0},
		"layer":   map[string]any{"minecraft:gold_block": 1}})
	img = readPNG(t, filepath.Join(dir, "y1.png"))
	colours(t, img, map[image.Point]string{{52 + 2*4 + 2, 46 + 2*4 + 2}: "yellow"})
}

// Errors exit 1 with nothing on stdout and a JSON message on stderr, and leave
// no partial output behind.
func TestErrors(t *testing.T) {
	t.Parallel()
	dir := workspace(t)
	if err := writeFile(filepath.Join(dir, "bad-views.json"), []byte(
		`[{"name": "ok", "position": [0, 6, 0], "yaw": 0, "pitch": 90}, {"name": "bad", "position": [0, 6, 0], "yaw": 0, "pitch": 95}]`)); err != nil {
		t.Fatal(err)
	}
	for _, tc := range []struct {
		args []string
		want string
	}{
		{[]string{"bogus"}, "invalid arguments for bogus, see --help"},
		{[]string{"--session", "a b", "sessions"}, "expected --session NAME COMMAND (1–24 letters, digits, _ or -)"},
		{[]string{"preview", "bogus"}, "See agent-minecraft preview --help for usage"},
		{[]string{"preview", "check"}, "check needs --pack DIR_OR_ZIP"},
		{[]string{"preview", "block", "stone", "out.png", "--pack", "nowhere"}, "Missing pack: " + filepath.Join(dir, "nowhere")},
		{[]string{"preview", "block", "stone", "out.png", "--bogus", "1"}, "Unexpected option --bogus"},
		{[]string{"preview", "block", "stone", "out.png", "--size", "8x8", "--size", "8x8"}, "Duplicate --size"},
		{[]string{"preview", "block", "stone", "out.png", "--size"}, "Missing value after --size"},
		{[]string{"preview", "block", "stone", "out.png", "--size", "0x10"}, "Image size exceeds 8192 per side or 16 megapixels"},
		{[]string{"preview", "texture", "fixture:block/checker", "out.jpg", "--pack", "pack"}, "Specify a .png output file"},
		{[]string{"preview", "texture", "fixture:block/missing", "out.png", "--pack", "pack"}, "Missing texture: fixture:block/missing"},
		{[]string{"preview", "texture", "fixture:block/strip", "out.png", "--pack", "pack", "--frame", "9"}, "Frame outside vertical strip of 4px squares"},
		{[]string{"preview", "texture", "out.png", "out.png"}, "Input and output must differ"},
		{[]string{"preview", "item", "fixture:widget", "out.png", "--pack", "pack", "--view", "sideways"}, "Invalid --view: sideways"},
		{[]string{"preview", "item", "fixture:block/swatch", "out.png", "--pack", "pack"},
			"No item definition 'items/fixture:block/swatch'; model 'fixture:block/swatch' exists, so render that as a raw model"},
		{[]string{"preview", "world", "world.tsv", "out.png", "0", "4", "4", "180"}, "See agent-minecraft preview --help for usage"},
		{[]string{"preview", "world", "world.tsv", "out.png", "0", "4", "4", "180", "95"}, "Pitch must be between -90 and 90"},
		{[]string{"preview", "world", "world.tsv", "--views", "bad-views.json", "--out", "out"}, "views[1] (bad): pitch outside -90.0..90.0"},
		{[]string{"preview", "inspect", "missing.tsv", "0", "1", "0"}, "Missing input: " + filepath.Join(dir, "missing.tsv")},
	} {
		got := fail(t, dir, tc.args...)
		if got != tc.want {
			t.Errorf("%v: error %q, want %q", tc.args, got, tc.want)
		}
	}
	// Some messages continue with usage.
	if got := fail(t, dir, "preview", "inspect", "world.tsv", "0", "1"); !strings.HasPrefix(got, "inspect needs INPUT X Y Z\n") {
		t.Errorf("inspect usage error %q", got)
	}
	for _, f := range files(t, dir) {
		if strings.HasPrefix(f, "out") {
			t.Errorf("failed command left %s", f)
		}
	}
}

// progressOnly checks that a successful render only reports progress on stderr.
func progressOnly(t *testing.T, r result) {
	t.Helper()
	for _, line := range strings.Split(strings.TrimSpace(string(r.stderr)), "\n") {
		if line != "" && !strings.HasPrefix(line, "preview: ") {
			t.Errorf("unexpected stderr line %q\n%s", line, r)
		}
	}
}

func zipPack(t *testing.T, dir, path string) {
	t.Helper()
	var buf bytes.Buffer
	w := zip.NewWriter(&buf)
	for _, name := range files(t, dir) {
		data, err := os.ReadFile(filepath.Join(dir, name))
		if err != nil {
			t.Fatal(err)
		}
		f, err := w.Create(name)
		if err != nil {
			t.Fatal(err)
		}
		f.Write(data)
	}
	if err := w.Close(); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(path, buf.Bytes(), 0o644); err != nil {
		t.Fatal(err)
	}
}

// Native commands must work without a Java executable or extracted renderer.
func TestNativePreview(t *testing.T) {
	dir := workspace(t)
	t.Setenv("PATH", t.TempDir())
	cache := t.TempDir()
	t.Setenv("MINECRAFT_HOME", cache)
	source := filepath.Join("pack", "assets", "fixture", "textures", "item", "widget.png")
	ok(t, dir, "preview", "texture", source, "local.png")
	if files := files(t, cache); len(files) != 0 {
		t.Fatalf("reading a local PNG populated the launcher cache: %v", files)
	}
}
