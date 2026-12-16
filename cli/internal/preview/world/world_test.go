package world

import (
	"bytes"
	"encoding/binary"
	"fmt"
	"image/png"
	"io"
	"math"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"testing"
)

func quiet(t *testing.T) {
	old := Log
	Log = io.Discard
	t.Cleanup(func() { Log = old })
}

func face(p, eu, ev, n V, tex, cull, facing int) Quad {
	return Quad{P: p, EU: eu, EV: ev, N: n, UU: 1, VV: 1, Tint: V{1, 1, 1}, Shade: 1, Tex: tex, Cull: cull, AO: 1, Facing: facing}
}

func cube(tex int) []Quad {
	return []Quad{
		face(V{0, 0, 0}, V{1, 0, 0}, V{0, 0, 1}, V{0, -1, 0}, tex, 0, 0),
		face(V{0, 1, 0}, V{1, 0, 0}, V{0, 0, 1}, V{0, 1, 0}, tex, 1, 1),
		face(V{0, 0, 0}, V{1, 0, 0}, V{0, 1, 0}, V{0, 0, -1}, tex, 2, 2),
		face(V{0, 0, 1}, V{1, 0, 0}, V{0, 1, 0}, V{0, 0, 1}, tex, 3, 3),
		face(V{0, 0, 0}, V{0, 0, 1}, V{0, 1, 0}, V{-1, 0, 0}, tex, 4, 4),
		face(V{1, 0, 0}, V{0, 0, 1}, V{0, 1, 0}, V{1, 0, 0}, tex, 5, 5),
	}
}

func solid(name int, opaque bool, emit int, same bool, model int) State {
	s := State{Name: name, Emit: emit, Open: -1, Full: -1, Parts: [][]Choice{{{1, model}}}}
	if opaque {
		s.Opaque, s.Block = 1, 63
	}
	if same {
		s.Same = 1
	}
	return s
}

// testBaked holds red stone, a white lamp and half-transparent blue glass.
func testBaked() *Baked {
	return &Baked{
		Textures: []Texture{{1, 1, false, []byte{255, 0, 0, 255}}, {1, 1, false, []byte{255, 255, 255, 255}}, {1, 1, true, []byte{0, 0, 255, 128}}},
		Models:   [][]Quad{cube(0), cube(1), cube(2)},
		States:   map[string]State{"stone": solid(0, true, 0, false, 0), "lamp": solid(1, true, 15, false, 1), "glass": solid(2, false, 0, true, 2)},
	}
}

func testView(x, y, z float64, night, fullbright bool, distance float64) View {
	return View{X: x, Y: y, Z: z, Width: 32, Height: 20, FOV: 70, Samples: 1, Night: night, Brightness: 1, Fullbright: fullbright, Distance: distance}
}

func box(x0, y0, z0, x1, y1, z1 int, state string) []string {
	var lines []string
	for x := x0; x <= x1; x++ {
		for y := y0; y <= y1; y++ {
			for z := z0; z <= z1; z++ {
				lines = append(lines, fmt.Sprintf("%d\t%d\t%d\t%s\t0", x, y, z, state))
			}
		}
	}
	return lines
}

func writeBlocks(t *testing.T, blocks []string) string {
	t.Helper()
	path := filepath.Join(t.TempDir(), "blocks.tsv")
	if err := os.WriteFile(path, []byte(strings.Join(blocks, "\n")+"\n"), 0o644); err != nil {
		t.Fatal(err)
	}
	return path
}

func render(t *testing.T, blocks []string, view View, sceneBase string) (string, error) {
	t.Helper()
	scene, err := Load(testBaked(), writeBlocks(t, blocks), view, nil)
	if err != nil {
		return "", err
	}
	out := filepath.Join(t.TempDir(), "out.png")
	return out, Render(scene, view, out, sceneBase)
}

// centre returns the middle pixel, looking along +z.
func centre(t *testing.T, blocks []string, view View) (r, g, b int) {
	t.Helper()
	out, err := render(t, blocks, view, "")
	if err != nil {
		t.Fatal(err)
	}
	data, err := os.ReadFile(out)
	if err != nil {
		t.Fatal(err)
	}
	img, err := png.Decode(bytes.NewReader(data))
	if err != nil {
		t.Fatal(err)
	}
	if size := img.Bounds().Size(); size.X != view.Width || size.Y != view.Height {
		t.Fatalf("picture is %v", size)
	}
	R, G, B, _ := img.At(view.Width/2, view.Height/2).RGBA()
	return int(R >> 8), int(G >> 8), int(B >> 8)
}

func TestDrawsTheNearestFaceFarFromTheOrigin(t *testing.T) {
	quiet(t)
	far := 20_000_000
	r, g, b := centre(t, box(far-4, -4, 5, far+4, 4, 5, "stone"), testView(float64(far)+.5, .5, .5, false, true, 64))
	if r != 255 || g != 0 || b != 0 {
		t.Fatalf("centre is %d %d %d", r, g, b)
	}
}

func TestBlendsGlassOnceAcrossAdjoiningPanes(t *testing.T) {
	quiet(t)
	blocks := append(box(-4, -4, 8, 4, 4, 8, "stone"), box(-4, -4, 4, 4, 4, 5, "glass")...)
	r, _, b := centre(t, blocks, testView(.5, .5, .5, false, true, 64))
	if r < 126 || r > 128 || b < 127 || b > 129 {
		t.Fatalf("glass over stone is red %d blue %d", r, b)
	}
}

func TestLampsLightASealedRoomAndDaylightDoesNot(t *testing.T) {
	quiet(t)
	var room []string
	for _, line := range box(-5, -5, -5, 5, 5, 5, "stone") {
		f := strings.Split(line, "\t")
		inner := true
		for _, v := range f[:3] {
			n, _ := strconv.Atoi(v)
			inner = inner && n > -5 && n < 5
		}
		if !inner {
			room = append(room, line)
		}
	}
	inside := testView(.5, .5, .5, false, false, 64)
	dark, _, _ := centre(t, room, inside)
	lit, _, _ := centre(t, append(room, "3\t0\t2\tlamp\t15"), inside)
	if dark >= 50 {
		t.Errorf("dark room was %d", dark)
	}
	if lit <= 180 {
		t.Errorf("lit room was %d", lit)
	}
}

func TestWritesBottomUpColourAndReverseDepth(t *testing.T) {
	quiet(t)
	base := filepath.Join(t.TempDir(), "estate")
	if _, err := render(t, box(-9, -9, 5, 9, 0, 5, "stone"), testView(.5, 1, .5, false, true, 64), base); err != nil {
		t.Fatal(err)
	}
	rgba, err := os.ReadFile(base + ".rgba")
	if err != nil {
		t.Fatal(err)
	}
	depth, err := os.ReadFile(base + ".depth")
	if err != nil {
		t.Fatal(err)
	}
	if len(rgba) != 32*20*4 || len(depth) != 32*20*4 {
		t.Fatalf("scene files hold %d and %d bytes", len(rgba), len(depth))
	}
	if !bytes.Equal(rgba[:4], []byte{255, 0, 0, 255}) { // the wall is below the eye
		t.Errorf("first pixel is %v", rgba[:4])
	}
	if d := math.Float32frombits(binary.LittleEndian.Uint32(depth)); math.Abs(float64(d-.05/4.5)) > 1e-6 {
		t.Errorf("first depth is %v", d)
	}
	if d := math.Float32frombits(binary.LittleEndian.Uint32(depth[32*19*4:])); d != 0 {
		t.Errorf("sky depth is %v", d)
	}
	if rgba[32*19*4+2] == 0 {
		t.Error("the sky has no blue")
	}
}

func TestReportsUnusableInput(t *testing.T) {
	quiet(t)
	view := testView(0, 0, 0, true, false, 64)
	for _, c := range []struct {
		blocks []string
		want   string
	}{
		{[]string{"0\t0\t0\tstone\t0", "0\t0\tstone"}, ":2: expected x, y, z, block state, light 0..15"},
		{[]string{"0\t0\t0\tstone\t16"}, ":1: expected"},
		{[]string{"0\t0\t0\t\t0"}, ":1: expected"},
		{[]string{"0\t0\t0\tstone\t0\t"}, ":1: expected"},
		{[]string{"2147483648\t0\t0\tstone\t0"}, ":1: expected"},
		{[]string{"0\t0\t0\tmissing\t0"}, ":1: no baked model for missing"},
		{[]string{"900\t0\t0\tstone\t0"}, "no blocks within --distance of the camera"},
		{[]string{"  ", "\t", "+0\t-0\t0\tstone\t+0", "1\t0\t0\tstone\t0\t1"}, ":4: expected"},
	} {
		if _, err := render(t, c.blocks, view, ""); err == nil || !strings.Contains(err.Error(), c.want) {
			t.Errorf("%q gave %v, want %q", c.blocks, err, c.want)
		}
	}
}

func TestReadsJavaLineEndings(t *testing.T) {
	for _, c := range []struct {
		in   string
		want []string
	}{
		{"a\r\nb\rc\n\nd", []string{"a", "b", "c", "", "d"}},
		{"a\r", []string{"a"}},
		{"a\n\n", []string{"a", ""}},
		{"", nil},
	} {
		var got []string
		for data := []byte(c.in); len(data) > 0; {
			advance, token, _ := splitLines(data, true)
			got = append(got, string(token))
			data = data[advance:]
		}
		if strings.Join(got, "|") != strings.Join(c.want, "|") || len(got) != len(c.want) {
			t.Errorf("%q split into %q", c.in, got)
		}
	}
	if !blank([]byte(" \t \u001f")) || blank([]byte(" ")) || blank([]byte("x")) {
		t.Error("blank does not follow Java's whitespace")
	}
}

func TestChecksViews(t *testing.T) {
	good := testView(0, 0, 0, false, false, 64)
	if err := Check(good); err != nil {
		t.Fatal(err)
	}
	for _, change := range []func(*View){
		func(v *View) { v.X = math.NaN() },
		func(v *View) { v.Pitch = math.Inf(1) },
		func(v *View) { v.Width = 0 },
		func(v *View) { v.Width, v.Height = math.MaxInt32, math.MaxInt32 },
		func(v *View) { v.Distance = math.Inf(1) },
		func(v *View) { v.Width, v.Height = 1<<16, 1<<15 },
		func(v *View) { v.Samples = 65 },
		func(v *View) { v.FOV = 180 },
		func(v *View) { v.Distance = 0 },
		func(v *View) { v.Brightness = 1.5 },
	} {
		v := good
		change(&v)
		if err := Check(v); err == nil || !strings.Contains(err.Error(), "a view value is out of range") {
			t.Errorf("%+v gave %v", v, err)
		}
	}
}

func TestRejectsBrokenBakedModels(t *testing.T) {
	quiet(t)
	tsv := writeBlocks(t, []string{"0\t0\t2\tstone\t0"})
	view := testView(.5, .5, .5, false, false, 64)
	for name, change := range map[string]func(*Baked){
		"missing model":   func(b *Baked) { b.States["stone"] = solid(0, true, 0, false, 9) },
		"missing texture": func(b *Baked) { b.Models[0] = append([]Quad{}, b.Models[0]...); b.Models[0][0].Tex = 7 },
		"short texture":   func(b *Baked) { b.Textures[0].RGBA = b.Textures[0].RGBA[:3] },
		"fluid models":    func(b *Baked) { s := b.States["stone"]; s.Fluid = 1; b.States["stone"] = s },
	} {
		b := testBaked()
		change(b)
		if _, err := Load(b, tsv, view, nil); err == nil {
			t.Errorf("%s loaded", name)
		}
	}
	if _, err := Load(testBaked(), tsv, view, []Prop{{Model: 5}}); err == nil {
		t.Error("a prop with a missing model loaded")
	}
}

// Pick must match the client's position hash; these come from the Java implementation.
func TestPicksLikeTheClient(t *testing.T) {
	three := []Choice{{1, 10}, {2, 11}, {3, 12}}
	two := []Choice{{1, 20}, {1, 21}}
	var got []int
	for _, p := range [][3]int{{0, 0, 0}, {1, 64, -1}, {1000, 61, -2000}, {-7, -64, 9}, {123456, 70, -654321}, {5, 5, 5}, {17, 3, -40}, {-1000, 100, 1000}, {2, 0, 3}, {9, 1, 4}} {
		got = append(got, Pick(three, p[0], p[1], p[2]), Pick(two, p[0], p[1], p[2]))
	}
	want := []int{10, 21, 11, 21, 12, 21, 12, 21, 12, 21, 12, 21, 12, 20, 11, 21, 12, 21, 12, 21}
	if fmt.Sprint(got) != fmt.Sprint(want) {
		t.Errorf("picked %v, Java picked %v", got, want)
	}
}

func TestReusesAndSharesScenes(t *testing.T) {
	quiet(t)
	view := testView(.5, .5, .5, false, false, 64)
	scene, err := Load(testBaked(), writeBlocks(t, box(-4, -4, 5, 4, 4, 5, "stone")), view, nil)
	if err != nil {
		t.Fatal(err)
	}
	dir := t.TempDir()
	done := make(chan error, 4)
	for i := range 4 {
		go func() {
			v := view
			v.Yaw = float64(i * 10)
			done <- Render(scene, v, filepath.Join(dir, fmt.Sprint(i, ".png")), filepath.Join(dir, fmt.Sprint(i)))
		}()
	}
	for range 4 {
		if err := <-done; err != nil {
			t.Fatal(err)
		}
	}
	if err := Render(scene, View{}, filepath.Join(dir, "bad.png"), ""); err == nil {
		t.Error("rendered an unchecked view")
	}
}
