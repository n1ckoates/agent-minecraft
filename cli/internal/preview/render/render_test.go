package render

import (
	"errors"
	"fmt"
	"image"
	"image/color"
	"io"
	"math"
	"os"
	"path/filepath"
	"reflect"
	"regexp"
	"strconv"
	"strings"
	"testing"

	"github.com/n1ckoates/agent-minecraft/cli/internal/preview/assets"
	"github.com/n1ckoates/agent-minecraft/cli/internal/preview/item"
	"github.com/n1ckoates/agent-minecraft/cli/internal/preview/pictures"
	"github.com/n1ckoates/agent-minecraft/cli/internal/preview/saves"
	"github.com/n1ckoates/agent-minecraft/cli/internal/preview/world"
)

// fake replaces the rendering libraries with a small in-memory world.
type fake struct {
	t        *testing.T
	blocks   func(v world.View) ([]string, error) // states near a read camera
	entities []item.Entity
	reads    []world.View
	baked    [][]string
	loads    []world.View
	renders  []world.View
	bases    []string
	items    []string
	failView func(v world.View) error
}

var idPattern = regexp.MustCompile(`^[a-z0-9_.-]+:[a-z0-9._/-]+$`)

// javaID mirrors Assets.id so these tests do not depend on the assets package.
func javaID(value string) (string, error) {
	q := value
	if !strings.Contains(q, ":") {
		q = "minecraft:" + q
	}
	if !idPattern.MatchString(q) || strings.Contains(q, "..") || strings.Contains(q, ":/") || strings.Contains(q, "//") {
		return "", fmt.Errorf("Invalid resource ID: %s", value)
	}
	return q, nil
}

func install(t *testing.T) *fake {
	f := &fake{t: t, blocks: func(world.View) ([]string, error) { return []string{"minecraft:stone"}, nil }}
	old, oldErr := lib, stderr
	t.Cleanup(func() { lib, stderr = old, oldErr })
	stderr = io.Discard
	scenes := map[*world.Scene]world.View{}
	lib = library{
		open:  func(string, string) (*assets.Assets, error) { return nil, nil },
		close: func(*assets.Assets) error { return nil },
		id:    javaID,
		read: func(input, tsv string, v world.View, worker saves.Worker) ([]string, []string, []item.Entity, error) {
			f.reads = append(f.reads, v)
			states, err := f.blocks(v)
			if err != nil {
				return nil, nil, nil, err
			}
			if err := os.WriteFile(tsv, []byte("0\t0\t0\tminecraft:stone\t0\n"), 0o600); err != nil {
				return nil, nil, nil, err
			}
			var extra []string
			if len(f.entities) > 0 {
				extra = []string{"minecraft:glass"}
			}
			return states, extra, f.entities, nil
		},
		bake: func(_ *assets.Assets, states []string, _ map[string]string) (*world.Baked, error) {
			f.baked = append(f.baked, states)
			return new(world.Baked), nil
		},
		entities: func(_ *assets.Assets, b *world.Baked, e []item.Entity, _ world.View) (*world.Baked, []world.Prop) {
			return b, make([]world.Prop, len(e))
		},
		check: func(v world.View) error {
			if v.Samples == 7 {
				return errors.New("bad camera")
			}
			return nil
		},
		load: func(_ *world.Baked, tsv string, v world.View, _ []world.Prop) (*world.Scene, error) {
			if _, err := os.Stat(tsv); err != nil {
				t.Errorf("scene loaded without its read: %v", err)
			}
			f.loads = append(f.loads, v)
			s := new(world.Scene)
			scenes[s] = v
			return s, nil
		},
		render: func(s *world.Scene, v world.View, output, base string) error {
			if f.failView != nil {
				if err := f.failView(v); err != nil {
					return err
				}
			}
			f.renders = append(f.renders, v)
			f.bases = append(f.bases, base)
			if base != "" {
				size := 4 * v.Width * v.Height
				os.WriteFile(base+".rgba", make([]byte, size), 0o600)
				os.WriteFile(base+".depth", make([]byte, size), 0o600)
			}
			return pictures.WritePNG(output, solid(v.Width, v.Height, color.RGBA{200, 100, 50, 255}))
		},
		item: func(_ *assets.Assets, id string, raw bool, view string, w, h int, yaw, pitch, cooldown float64, flag bool) (image.Image, error) {
			f.items = append(f.items, fmt.Sprintf("%v %v %v %v %v %v %v %v %v", id, raw, view, w, h, yaw, pitch, cooldown, flag))
			return solid(w, h, color.RGBA{0, 0, 0, 0}), nil
		},
	}
	return f
}

func solid(w, h int, c color.RGBA) *image.RGBA {
	img := image.NewRGBA(image.Rect(0, 0, w, h))
	fill(img, img.Bounds(), c)
	return img
}

// effect writes one frame per tick after checking the scene input.
func effect(t *testing.T, calls *[]string) Effect {
	return func(folder, pack, backend, chain string, w, h int, ticks []int, start int) (map[string]any, error) {
		for _, ext := range []string{".rgba", ".depth"} {
			if info, err := os.Stat(filepath.Join(folder, "input"+ext)); err != nil || info.Size() != int64(4*w*h) {
				t.Errorf("missing input%s: %v", ext, err)
			}
		}
		*calls = append(*calls, fmt.Sprint(backend, " ", chain, " ", ticks, " ", start))
		for _, tick := range ticks {
			if err := pictures.WritePNG(filepath.Join(folder, strconv.Itoa(tick)+".png"), solid(w, h, color.RGBA{10, 20, 30, 255})); err != nil {
				return nil, err
			}
		}
		return map[string]any{"effects": strings.Split(chain, ",")}, nil
	}
}

func size(t *testing.T, path string) (int, int) {
	t.Helper()
	img, err := pictures.ReadImage(path)
	if err != nil {
		t.Fatal(err)
	}
	return img.Bounds().Dx(), img.Bounds().Dy()
}

func TestSingleArgumentErrors(t *testing.T) {
	install(t)
	dir := t.TempDir()
	out := filepath.Join(dir, "out.png")
	in := filepath.Join(dir, "in.schem")
	cases := []struct {
		args []string
		want string
	}{
		{nil, Help},
		{[]string{"texture", "x", out}, Help},
		{[]string{"block", "stone"}, Help},
		{[]string{"block", "stone", out, "--size"}, "Missing value after --size"},
		{[]string{"block", "stone", out, "--fov", "10", "--fov", "20"}, "Duplicate --fov"},
		{[]string{"block", "stone", "out.jpg"}, "Specify a .png output file"},
		{[]string{"block", "stone", out, "--feet"}, "Unexpected option --feet"},
		{[]string{"block", "stone", out, "--pitch", "91"}, "--pitch outside -90.0..90.0"},
		{[]string{"block", "stone", out, "--samples", "9"}, "--samples outside 1..8"},
		{[]string{"block", "stone", out, "--samples", "x"}, `For input string: "x"`},
		{[]string{"block", "stone", out, "--size", "10"}, "Expected --size WIDTHxHEIGHT"},
		{[]string{"block", "stone", out, "--size", "9000x10"}, "Image size exceeds 8192 per side or 16 megapixels"},
		{[]string{"block", "stone", out, "--time", "noon"}, "Invalid --time: noon"},
		{[]string{"block", "stone stone", out}, "Invalid block state"},
		{[]string{"block", "stone", out, "--pack", filepath.Join(dir, "nope")}, "Missing pack: " + filepath.Join(dir, "nope")},
		{[]string{"block", "stone", out, "--ticks", "5"}, "Unexpected option --ticks"},
		{[]string{"block", "stone", out, "--effects", "blur", "--ticks", "5,5"}, "Expected up to 24 increasing ticks in 0..1200"},
		{[]string{"block", "stone", out, "--effects", "Bad"}, "Invalid resource ID: Bad"},
		{[]string{"block", "stone", out, "--effects", "blur", "--backend", "metal"}, "Invalid --backend: metal"},
		{[]string{"world", in, in, "0", "0", "0", "0", "0"}, "Specify a .png output file"},
		{[]string{"world", out, out, "0", "0", "0", "0", "0"}, "Input and output must differ"},
		{[]string{"world", in, out, "0", "0", "0", "0", "91"}, "Pitch must be between -90 and 90"},
		{[]string{"world", in, out, "0", "4e7", "0", "0", "0"}, "Invalid coordinate or angle"},
		{[]string{"world", in, out, "0", "y", "0", "0", "0"}, `For input string: "y"`},
		{[]string{"world", in, out, "0", "0", "0", "0"}, Help},
		{[]string{"item", "stick", out, "--view", "side"}, "Invalid --view: side"},
		{[]string{"item", "stick", out, "--cooldown", "2"}, "--cooldown outside 0.0..1.0"},
		{[]string{"item", "Stick", out}, "Invalid resource ID: Stick"},
		{[]string{"model", "stick", out, "--effects", "blur"}, "Unexpected option --effects"},
	}
	for _, c := range cases {
		_, err := Run(c.args, "client.jar", nil, nil, nil)
		if err == nil || err.Error() != c.want {
			t.Errorf("%q: got %v, want %q", c.args, err, c.want)
		}
	}
}

func TestBlock(t *testing.T) {
	f := install(t)
	out := filepath.Join(t.TempDir(), "nested", "block.png")
	result, err := Run([]string{"block", "oak_log[axis=x]", out, "--size", "64x48", "--yaw", "90", "--pitch", "0"}, "client.jar", nil, nil, nil)
	if err != nil {
		t.Fatal(err)
	}
	want := map[string]any{"command": "block", "states": 1, "props": 0, "width": 64, "height": 48, "path": out}
	if !reflect.DeepEqual(result, want) {
		t.Fatalf("got %v", result)
	}
	if !reflect.DeepEqual(f.baked, [][]string{{"minecraft:oak_log[axis=x]"}}) {
		t.Errorf("baked %v", f.baked)
	}
	v := f.renders[0]
	if math.Abs(v.X-3.8) > 1e-9 || math.Abs(v.Y-0.5) > 1e-9 || math.Abs(v.Z-0.5) > 1e-9 {
		t.Errorf("camera at %v %v %v", v.X, v.Y, v.Z)
	}
	if v.FOV != 33 || v.Night || v.Samples != 3 || v.Brightness != 0.5 || v.Distance != 160 || f.bases[0] != "" {
		t.Errorf("view %+v base %q", v, f.bases[0])
	}
	if w, h := size(t, out); w != 64 || h != 48 {
		t.Errorf("size %dx%d", w, h)
	}
}

func TestWorldWithEffects(t *testing.T) {
	f := install(t)
	f.entities = []item.Entity{{Kind: "display", Billboard: "fixed"}}
	dir := t.TempDir()
	save := filepath.Join(dir, "save")
	os.Mkdir(save, 0o755)
	out := filepath.Join(dir, "world.png")
	var calls []string
	result, err := Run([]string{"world", save, out, "1", "64", "2", "90", "10", "--feet", "--size", "100x60", "--effects", "blur,foo:glow", "--ticks", "0,5,9,12", "--start", "7"}, "client.jar", nil, nil, effect(t, &calls))
	if err != nil {
		t.Fatal(err)
	}
	if v := f.reads[0]; math.Abs(v.Y-65.62) > 1e-9 || v.Distance != 48 || !v.Night || v.FOV != 70 {
		t.Errorf("read view %+v", v)
	}
	if !reflect.DeepEqual(f.baked[0], []string{"minecraft:stone", "minecraft:glass"}) {
		t.Errorf("baked %v", f.baked)
	}
	if !reflect.DeepEqual(calls, []string{"vulkan minecraft:blur,foo:glow [0 5 9 12] 7"}) {
		t.Errorf("effect calls %v", calls)
	}
	if result["states"] != 1 || result["props"] != 1 || result["backend"] != "vulkan" || !reflect.DeepEqual(result["ticks"], []int{0, 5, 9, 12}) {
		t.Errorf("result %v", result)
	}
	// Three columns of 100x60 frames, each with a 28-pixel label row.
	if w, h := size(t, out); w != 300 || h != 2*(60+28) || result["width"] != 300 || result["height"] != 176 {
		t.Errorf("sheet %dx%d, result %v", w, h, result)
	}
}

func TestItemViews(t *testing.T) {
	f := install(t)
	dir := t.TempDir()
	for _, c := range []struct {
		args []string
		want string
		w, h int
	}{
		{[]string{"item", "stick"}, "minecraft:stick false turntable 512 512 NaN NaN 0 false", 512, 512},
		{[]string{"item", "stick", "--view", "firstperson", "--flag"}, "minecraft:stick false firstperson 960 540 NaN NaN 0 true", 960, 540},
		{[]string{"model", "item/stick", "--view", "thirdperson", "--yaw", "10", "--cooldown", "0.5"}, "minecraft:item/stick true thirdperson 480 640 10 NaN 0.5 false", 480, 640},
	} {
		f.items = nil
		out := filepath.Join(dir, "item.png")
		args := append([]string{c.args[0], c.args[1], out}, c.args[2:]...)
		result, err := Run(args, "client.jar", nil, nil, nil)
		if err != nil {
			t.Fatal(err)
		}
		if f.items[0] != c.want || result["width"] != c.w || result["height"] != c.h || result["command"] != c.args[0] {
			t.Errorf("%v: %v %v", c.args, f.items, result)
		}
	}
}

func TestParseViewErrors(t *testing.T) {
	d := batchDefaults{view: world.View{Width: 800, Height: 500, FOV: 70, Samples: 3, Brightness: 0.5, Distance: 48}, ticks: []int{10}}
	cases := map[string]string{
		`{`:                          "Views file is not valid JSON: unexpected EOF",
		`[]`:                         "Views file must hold a non-empty JSON array of camera records",
		`{}`:                         "Views file must hold a non-empty JSON array of camera records",
		`[1]`:                        "views[0]: expected an object",
		`[{"zoom":1,"name":5}]`:      `views[0]: unknown key "zoom"`,
		`[{"position":[0,0,0]}]`:     "views[0]: missing name",
		`[{"name":5}]`:               "views[0]: name must be a string",
		`[{"name":"-a"}]`:            "views[0]: name must be 1-64 letters, digits, '.', '_' or '-', starting with a letter or digit",
		`[{"name":"Contact-Sheet"}]`: "views[0]: duplicate or reserved name Contact-Sheet",
		`[{"name":"a","position":[0,0,0],"yaw":0,"pitch":0},{"name":"A"}]`:                "views[1]: duplicate or reserved name A",
		`[{"name":"a","position":[0,0]}]`:                                                 "views[0] (a): position must be [x, y, z]",
		`[{"name":"a","position":[0,"1",0]}]`:                                             "views[0] (a): position must be a number",
		`[{"name":"a","position":[0,1e8,0]}]`:                                             "views[0] (a): position is out of range",
		`[{"name":"a","position":[0,0,0],"yaw":0}]`:                                       "views[0] (a): yaw and pitch are required",
		`[{"name":"a","position":[0,0,0],"yaw":null,"pitch":0}]`:                          "views[0] (a): yaw must be a number",
		`[{"name":"a","position":[0,0,0],"yaw":0,"pitch":95}]`:                            "views[0] (a): pitch outside -90.0..90.0",
		`[{"name":"a","position":[0,0,0],"yaw":0,"pitch":0,"feet":1}]`:                    "views[0] (a): feet must be true or false",
		`[{"name":"a","position":[0,0,0],"yaw":0,"pitch":0,"size":"10"}]`:                 `views[0] (a): size must be "WIDTHxHEIGHT" or [width, height]`,
		`[{"name":"a","position":[0,0,0],"yaw":0,"pitch":0,"size":[1.5,2]}]`:              `views[0] (a): size must be "WIDTHxHEIGHT" or [width, height]`,
		`[{"name":"a","position":[0,0,0],"yaw":0,"pitch":0,"size":[0,2]}]`:                "views[0] (a): Image size exceeds 8192 per side or 16 megapixels",
		`[{"name":"a","position":[0,0,0],"yaw":0,"pitch":0,"time":"dusk"}]`:               "views[0] (a): time must be day or night",
		`[{"name":"a","position":[0,0,0],"yaw":0,"pitch":0,"fov":0}]`:                     "views[0] (a): fov outside 1.0..170.0",
		`[{"name":"a","position":[0,0,0],"yaw":0,"pitch":0,"samples":2.5}]`:               "views[0] (a): samples must be a whole number",
		`[{"name":"a","position":[0,0,0],"yaw":0,"pitch":0,"samples":9}]`:                 "views[0] (a): samples outside 1.0..8.0",
		`[{"name":"a","position":[0,0,0],"yaw":0,"pitch":0,"distance":600}]`:              "views[0] (a): distance outside 1.0..512.0",
		`[{"name":"a","position":[0,0,0],"yaw":0,"pitch":0,"effects":[""]}]`:              "views[0] (a): effects must be IDs",
		`[{"name":"a","position":[0,0,0],"yaw":0,"pitch":0,"effects":{}}]`:                "views[0] (a): effects must be a string, an array of IDs or null",
		`[{"name":"a","position":[0,0,0],"yaw":0,"pitch":0,"effects":"X"}]`:               "Invalid resource ID: X",
		`[{"name":"a","position":[0,0,0],"yaw":0,"pitch":0,"ticks":5}]`:                   "views[0] (a): ticks need effects",
		`[{"name":"a","position":[0,0,0],"yaw":0,"pitch":0,"effects":"b","ticks":[1,1]}]`: "views[0] (a): ticks: expected up to 24 increasing ticks in 0..1200",
		`[{"name":"a","position":[0,0,0],"yaw":0,"pitch":0,"effects":"b","ticks":[1.0]}]`: "views[0] (a): ticks: expected up to 24 increasing ticks in 0..1200",
	}
	old := lib.id
	lib.id = javaID
	defer func() { lib.id = old }()
	for input, want := range cases {
		_, err := parseViews([]byte(input), d)
		if err == nil || err.Error() != want {
			t.Errorf("%s: got %v, want %q", input, err, want)
		}
	}
	many := "[" + strings.Repeat(`{},`, MaxViews) + "{}]"
	if _, err := parseViews([]byte(many), d); err == nil || err.Error() != "Views file holds more than 256 views" {
		t.Errorf("many views: %v", err)
	}
}

func TestParseViewDefaults(t *testing.T) {
	old := lib.id
	lib.id = javaID
	defer func() { lib.id = old }()
	base := world.View{Width: 800, Height: 500, FOV: 70, Samples: 3, Night: true, Brightness: 0.5, Distance: 48}
	shots, err := parseViews([]byte(`[
		{"name":"a","position":[1,2,3],"yaw":45,"pitch":-10},
		{"name":"b","position":[1,2,3],"yaw":45,"pitch":-10,"feet":false,"size":"64x32","time":"day","fov":90,"samples":1,"brightness":1,"fullbright":true,"distance":16,"effects":["blur","x:y"],"ticks":"0,4"},
		{"name":"c","position":[1,2,3],"yaw":45,"pitch":-10,"size":[10,20],"effects":null,"ticks":null}
	]`), batchDefaults{base, true, "minecraft:glow", []int{10}})
	if err == nil {
		t.Fatal("null ticks should fail when effects are cleared")
	}
	shots, err = parseViews([]byte(`[
		{"name":"a","position":[1,2,3],"yaw":45,"pitch":-10},
		{"name":"b","position":[1,2,3],"yaw":45,"pitch":-10,"feet":false,"size":"64x32","time":"day","fov":90,"samples":1,"brightness":1,"fullbright":true,"distance":16,"effects":["blur","x:y"],"ticks":"0,4"},
		{"name":"c","position":[1,2,3],"yaw":45,"pitch":-10,"size":[10,20],"effects":null}
	]`), batchDefaults{base, true, "minecraft:glow", []int{10}})
	if err != nil {
		t.Fatal(err)
	}
	a := base
	a.X, a.Y, a.Z, a.Yaw, a.Pitch = 1, 3.62, 3, 45, -10
	want := []shot{
		{"a", a, "minecraft:glow", []int{10}},
		{"b", world.View{X: 1, Y: 2, Z: 3, Yaw: 45, Pitch: -10, Width: 64, Height: 32, FOV: 90, Samples: 1, Brightness: 1, Fullbright: true, Distance: 16}, "minecraft:blur,x:y", []int{0, 4}},
		{"c", world.View{X: 1, Y: 3.62, Z: 3, Yaw: 45, Pitch: -10, Width: 10, Height: 20, FOV: 70, Samples: 3, Night: true, Brightness: 0.5, Distance: 48}, "", []int{10}},
	}
	if !reflect.DeepEqual(shots, want) {
		t.Errorf("got %+v\nwant %+v", shots, want)
	}
}

func at(name string, x, y, z, distance float64) shot {
	return shot{name: name, view: world.View{X: x, Y: y, Z: z, Distance: distance, Width: 10, Height: 10, Samples: 3}}
}

func TestGroupAndReader(t *testing.T) {
	// Reach 11 makes a 22-wide box; boxes merge while the union stays within 33.
	shots := []shot{at("a", 0, 0, 0, 10), at("b", 11, 0, 0, 10), at("c", 12, 0, 0, 10), at("d", 5, 5, 5, 10), at("e", 0, 0, 100, 10)}
	var names [][]string
	for _, g := range group(shots) {
		var n []string
		for _, s := range g {
			n = append(n, s.name)
		}
		names = append(names, n)
	}
	if !reflect.DeepEqual(names, [][]string{{"a", "b", "d"}, {"c"}, {"e"}}) {
		t.Errorf("groups %v", names)
	}
	v := reader([]shot{shots[0], shots[1], shots[3]})
	if v.X != 5.5 || v.Y != 2.5 || v.Z != 2.5 || v.Yaw != 0 || math.Abs(v.Distance-(33.0/2-1+1e-6)) > 1e-12 {
		t.Errorf("reader %+v", v)
	}
	for _, s := range []shot{shots[0], shots[1], shots[3]} {
		r, o := ownBox(v), ownBox(s.view)
		for k := range 3 {
			if r[k] > o[k] || r[k+3] < o[k+3] {
				t.Errorf("reader misses %s on axis %d", s.name, k)
			}
		}
	}
	if !reflect.DeepEqual(reader(shots[:1]), shots[0].view) {
		t.Error("single reader should keep the view")
	}
}

func writeViews(t *testing.T, dir, body string) string {
	path := filepath.Join(dir, "views.json")
	if err := os.WriteFile(path, []byte(body), 0o600); err != nil {
		t.Fatal(err)
	}
	return path
}

func TestBatchPartialFailureAndSheet(t *testing.T) {
	f := install(t)
	dir := t.TempDir()
	source := filepath.Join(dir, "area.schem")
	os.WriteFile(source, []byte("x"), 0o600)
	// A shared read over 50 blocks fails, and nothing exists beyond x=500.
	f.blocks = func(v world.View) ([]string, error) {
		if v.Distance > 50 {
			return nil, errors.New("read too large")
		}
		if v.X > 500 {
			return nil, nil
		}
		return []string{fmt.Sprintf("minecraft:b%d", int(v.X))}, nil
	}
	f.failView = func(v world.View) error {
		if v.Yaw == 13 {
			return errors.New("renderer crashed")
		}
		return nil
	}
	views := writeViews(t, dir, `[
		{"name":"near1","position":[0,0,0],"yaw":0,"pitch":0,"distance":40},
		{"name":"near2","position":[20,0,0],"yaw":90,"pitch":0,"distance":40},
		{"name":"empty","position":[1000,0,0],"yaw":0,"pitch":0,"distance":40},
		{"name":"broken","position":[0,0,0],"yaw":13,"pitch":0,"distance":40},
		{"name":"camera","position":[0,0,0],"yaw":0,"pitch":0,"distance":40,"samples":7},
		{"name":"same","position":[0,0,0],"yaw":45,"pitch":5,"distance":40,"size":"30x20"}
	]`)
	out := filepath.Join(dir, "out")
	result, err := Run([]string{"world", source, "--views", views, "--out", out, "--contact-sheet", "--size", "40x30"}, "client.jar", nil, nil, nil)
	if err == nil || err.Error() != "3 views failed" {
		t.Fatalf("error %v", err)
	}
	if result["failed"] != 3 || result["command"] != "world" || result["reads"] != 5 || result["states"] != 2 {
		t.Errorf("result %v", result)
	}
	if _, ok := result["backend"]; ok {
		t.Error("backend reported without effects")
	}
	entries := result["views"].([]any)
	errorsByName := map[string]string{}
	for _, e := range entries {
		m := e.(map[string]any)
		if msg, ok := m["error"]; ok {
			errorsByName[m["name"].(string)] = msg.(string)
		} else if w, h := size(t, m["path"].(string)); w != m["width"] || h != m["height"] {
			t.Errorf("%v size %dx%d", m, w, h)
		}
	}
	want := map[string]string{"empty": "No blocks or displays near the camera", "broken": "renderer crashed", "camera": "bad camera"}
	if !reflect.DeepEqual(errorsByName, want) {
		t.Errorf("errors %v", errorsByName)
	}
	if got := entries[5].(map[string]any); got["width"] != 30 || got["height"] != 20 || got["path"] != filepath.Join(out, "same.png") {
		t.Errorf("same %v", got)
	}
	// One failed shared read, then each member of it, then the distant view.
	if len(f.reads) != 1+6 {
		t.Errorf("reads %d", len(f.reads))
	}
	if !reflect.DeepEqual(f.baked, [][]string{{"minecraft:b0", "minecraft:b20"}}) {
		t.Errorf("baked %v", f.baked)
	}
	// Columns: ceil(sqrt(6)) = 3, two rows of 40x30 cells.
	if result["sheet"] != filepath.Join(out, "contact-sheet.png") {
		t.Errorf("sheet %v", result["sheet"])
	}
	if w, h := size(t, result["sheet"].(string)); w != 6+3*46 || h != 6+2*(30+24+6) {
		t.Errorf("sheet %dx%d", w, h)
	}
}

func TestBatchSceneReuse(t *testing.T) {
	f := install(t)
	dir := t.TempDir()
	source := filepath.Join(dir, "r.0.0.mca")
	os.WriteFile(source, []byte("x"), 0o600)
	views := writeViews(t, dir, `[
		{"name":"b","position":[0,0,0],"yaw":90,"pitch":0},
		{"name":"a","position":[0,0,0],"yaw":0,"pitch":0},
		{"name":"c","position":[1,0,0],"yaw":0,"pitch":0}
	]`)
	run := func() map[string]any {
		f.loads = nil
		result, err := Run([]string{"world", source, "--views", views, "--out", filepath.Join(dir, "out")}, "client.jar", nil, nil, nil)
		if err != nil {
			t.Fatal(err)
		}
		return result
	}
	result := run()
	if len(f.loads) != 2 || result["reads"] != 1 {
		t.Errorf("loads %d, result %v", len(f.loads), result)
	}
	if math.Abs(f.reads[0].Distance-48.5) > 1e-5 || f.reads[0].Width != 800 || !f.reads[0].Night {
		t.Errorf("save defaults %+v", f.reads[0])
	}
	f.entities = []item.Entity{{Kind: "display", Billboard: "center"}}
	run()
	if len(f.loads) != 3 {
		t.Errorf("billboards need a scene per angle, got %d loads", len(f.loads))
	}
	f.entities = []item.Entity{{Kind: "painting"}}
	run()
	if len(f.loads) != 2 {
		t.Errorf("fixed props share scenes, got %d loads", len(f.loads))
	}
}

func TestBatchEffects(t *testing.T) {
	install(t)
	dir := t.TempDir()
	source := filepath.Join(dir, "area.schem")
	os.WriteFile(source, []byte("x"), 0o600)
	views := writeViews(t, dir, `[
		{"name":"plain","position":[0,0,0],"yaw":0,"pitch":0,"effects":null},
		{"name":"one","position":[0,0,0],"yaw":0,"pitch":0},
		{"name":"many","position":[0,0,0],"yaw":0,"pitch":0,"effects":"blur","ticks":[0,5]}
	]`)
	var calls []string
	out := filepath.Join(dir, "out")
	result, err := Run([]string{"world", source, "--views", views, "--out", out, "--size", "50x40", "--effects", "glow", "--backend", "opengl", "--start", "3"}, "client.jar", nil, nil, effect(t, &calls))
	if err != nil {
		t.Fatal(err)
	}
	want := []string{"opengl minecraft:glow [10] 3", "opengl minecraft:blur [0 5] 3"}
	if !reflect.DeepEqual(calls, want) {
		t.Errorf("calls %v", calls)
	}
	entries := result["views"].([]any)
	if _, ok := entries[0].(map[string]any)["effects"]; ok || result["backend"] != "opengl" {
		t.Errorf("result %v", result)
	}
	many := entries[2].(map[string]any)
	if many["width"] != 100 || many["height"] != 68 || !reflect.DeepEqual(many["ticks"], []int{0, 5}) || !reflect.DeepEqual(many["effects"], []string{"minecraft:blur"}) {
		t.Errorf("many %v", many)
	}
}

func TestBatchArgumentErrors(t *testing.T) {
	install(t)
	dir := t.TempDir()
	source := filepath.Join(dir, "area")
	os.Mkdir(source, 0o755)
	file := filepath.Join(dir, "file.schem")
	os.WriteFile(file, []byte("x"), 0o600)
	views := writeViews(t, dir, `[{"name":"a","position":[0,0,0],"yaw":0,"pitch":0}]`)
	cases := []struct {
		args []string
		want string
	}{
		{[]string{"world", source, "extra", "--views", views, "--out", dir}, Help},
		{[]string{"world", filepath.Join(dir, "none"), "--views", views, "--out", dir}, "Missing input: " + filepath.Join(dir, "none")},
		{[]string{"world", source, "--views", views}, "world --views needs --out DIR"},
		{[]string{"world", source, "--views", views, "--out", dir, "--ticks", "5"}, "--ticks, --start and --backend need effects"},
		{[]string{"world", source, "--views", views, "--out", dir, "--yaw", "5"}, "Unexpected option --yaw"},
		{[]string{"world", source, "--views", views, "--out", filepath.Join(source, "renders")}, "Keep --out outside the input and pack: " + filepath.Join(source, "renders")},
		{[]string{"world", source, "--views", views, "--out", views}, "--out must be a directory: " + views},
		{[]string{"world", file, "--views", views, "--out", file}, "--out must be a directory: " + file},
	}
	for _, c := range cases {
		result, err := Run(c.args, "client.jar", nil, nil, nil)
		if err == nil || err.Error() != c.want || result != nil {
			t.Errorf("%q: got %v %v, want %q", c.args, result, err, c.want)
		}
	}
}

func TestWithin(t *testing.T) {
	for _, c := range []struct {
		path, dir string
		want      bool
	}{
		{"/a/b", "/a", true}, {"/a", "/a", true}, {"/ab", "/a", false}, {"/a/..b", "/a", true}, {"/x", "/", true},
	} {
		if got := within(c.path, c.dir); got != c.want {
			t.Errorf("within(%q, %q) = %v", c.path, c.dir, got)
		}
	}
}

func TestJavaNumbers(t *testing.T) {
	for v, want := range map[float64]string{
		0: "0.0", 1: "1.0", -90: "-90.0", 0.5: "0.5", 1e7: "1.0E7", 1.5e-4: "1.5E-4", 0.001: "0.001", 123456.789: "123456.789", 3.0e10: "3.0E10",
	} {
		if got := javaDouble(v); got != want {
			t.Errorf("javaDouble(%v) = %s, want %s", v, got, want)
		}
	}
	for in, want := range map[string]float64{" 5 ": 5, "1d": 1, "2.5F": 2.5, "0x1p3": 8, ".5": 0.5, "1e400": math.Inf(1), "-Infinity": math.Inf(-1)} {
		if got, err := parseDouble(in); err != nil || got != want {
			t.Errorf("parseDouble(%q) = %v %v", in, got, err)
		}
	}
	for _, in := range []string{"inf", "Inf", "nan", "1_0", "", "x", "1e"} {
		if _, err := parseDouble(in); err == nil {
			t.Errorf("parseDouble(%q) accepted", in)
		}
	}
}

func TestContactSheetFailedTile(t *testing.T) {
	dir := t.TempDir()
	big := filepath.Join(dir, "big.png")
	pictures.WritePNG(big, solid(840, 300, color.RGBA{255, 0, 0, 255}))
	out := filepath.Join(dir, "sheet.png")
	if err := contactSheet([]string{"big", "a-very-long-name-that-will-not-fit-at-all-in-the-cell", "c"}, []string{big, "", ""}, out); err != nil {
		t.Fatal(err)
	}
	img, err := pictures.ReadImage(out)
	if err != nil {
		t.Fatal(err)
	}
	// Two columns; the 840x300 picture fits a 420x150 cell.
	if img.Bounds().Dx() != 6+2*426 || img.Bounds().Dy() != 6+2*(150+24+6) {
		t.Fatalf("size %v", img.Bounds())
	}
	if r, g, b, _ := img.At(10, 10).RGBA(); r>>8 != 255 || g != 0 || b != 0 {
		t.Errorf("thumbnail pixel %v", img.At(10, 10))
	}
	if r, g, b, _ := img.At(432+5, 10).RGBA(); r>>8 != 70 || g>>8 != 28 || b>>8 != 28 {
		t.Errorf("failed tile %v", img.At(437, 10))
	}
}
