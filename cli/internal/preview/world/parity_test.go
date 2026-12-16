package world

import (
	"bufio"
	"crypto/sha256"
	"encoding/hex"
	"image/png"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"testing"
)

// The digests in testdata/parity/expected.txt come from the Java renderer. To refresh them after a
// deliberate change, compile testdata/parity/ParityDump.java with Baked, WorldView, WorldRenderer,
// WorldRendererScene and WorldRendererTracer from preview/src/main/java at commit 7d3eabb and run
//
//	java -cp <classes> com.nickoates.agentminecraft.preview.ParityDump cli/internal/preview/world/testdata/parity
//
// from the repository root.

type fields struct {
	t    *testing.T
	list []string
}

func (f *fields) next() string {
	f.t.Helper()
	if len(f.list) == 0 {
		f.t.Fatal("parity fixture line ended early")
	}
	v := f.list[0]
	f.list = f.list[1:]
	return v
}

func (f *fields) int() int {
	f.t.Helper()
	v, err := strconv.Atoi(f.next())
	if err != nil {
		f.t.Fatal(err)
	}
	return v
}

func (f *fields) float32() float32 {
	f.t.Helper()
	v, err := strconv.ParseFloat(f.next(), 32)
	if err != nil {
		f.t.Fatal(err)
	}
	return float32(v)
}

func (f *fields) float64() float64 {
	f.t.Helper()
	v, err := strconv.ParseFloat(f.next(), 64)
	if err != nil {
		f.t.Fatal(err)
	}
	return v
}

func (f *fields) bool() bool { return f.next() == "true" }

func (f *fields) v() V { return V{f.float32(), f.float32(), f.float32()} }

func fixtureLines(t *testing.T, name string) []*fields {
	t.Helper()
	data, err := os.ReadFile(filepath.Join("testdata", "parity", name))
	if err != nil {
		t.Fatal(err)
	}
	var out []*fields
	for _, line := range strings.Split(strings.TrimRight(string(data), "\n"), "\n") {
		out = append(out, &fields{t, strings.Fields(line)})
	}
	return out
}

func parityBaked(t *testing.T) *Baked {
	lines := fixtureLines(t, "baked.txt")
	line := func() *fields { l := lines[0]; lines = lines[1:]; return l }
	b := &Baked{States: map[string]State{}}
	for n := line().int(); n > 0; n-- {
		f := line()
		tex := Texture{W: f.int(), H: f.int(), Partial: f.int() != 0}
		for len(f.list) > 0 {
			tex.RGBA = append(tex.RGBA, byte(f.int()))
		}
		b.Textures = append(b.Textures, tex)
	}
	for n := line().int(); n > 0; n-- {
		model := []Quad{}
		for q := line().int(); q > 0; q-- {
			f := line()
			model = append(model, Quad{P: f.v(), EU: f.v(), EV: f.v(), N: f.v(),
				U: f.float32(), V: f.float32(), UU: f.float32(), UV: f.float32(), VU: f.float32(), VV: f.float32(),
				Tint: f.v(), Shade: f.float32(), Tex: f.int(), Cull: f.int(), Glow: f.int(), AO: f.int(), Fluid: f.int(), Facing: f.int()})
		}
		b.Models = append(b.Models, model)
	}
	for n := line().int(); n > 0; n-- {
		f := line()
		key := f.next()
		s := State{Name: f.int(), Opaque: f.int(), Block: f.int(), Dims: f.int(), Same: f.int(), Emit: f.int(), Fluid: f.int(), Open: f.int(), Full: f.int()}
		for p := f.int(); p > 0; p-- {
			part := []Choice{}
			for c := f.int(); c > 0; c-- {
				part = append(part, Choice{Weight: f.int(), Model: f.int()})
			}
			s.Parts = append(s.Parts, part)
		}
		b.States[key] = s
	}
	return b
}

func digest(t *testing.T, path string) string {
	t.Helper()
	data, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	sum := sha256.Sum256(data)
	return hex.EncodeToString(sum[:])
}

func TestMatchesJavaRenderer(t *testing.T) {
	quiet(t)
	baked := parityBaked(t)
	var props []Prop
	for _, f := range fixtureLines(t, "props.txt") {
		props = append(props, Prop{f.int(), f.int(), f.int(), f.int()})
	}
	tsv := filepath.Join("testdata", "parity", "blocks.tsv")
	for _, f := range fixtureLines(t, "expected.txt") {
		name := f.next()
		view := View{X: f.float64(), Y: f.float64(), Z: f.float64(), Yaw: f.float64(), Pitch: f.float64(), Width: f.int(), Height: f.int(),
			FOV: f.float64(), Samples: f.int(), Night: f.bool(), Brightness: f.float64(), Fullbright: f.bool(), Distance: f.float64()}
		wantColour, wantDepth := f.next(), f.next()
		t.Run(name, func(t *testing.T) {
			scene, err := Load(baked, tsv, view, props)
			if err != nil {
				t.Fatal(err)
			}
			dir := t.TempDir()
			base, picture := filepath.Join(dir, "scene"), filepath.Join(dir, "render.png")
			if err := Render(scene, view, picture, base); err != nil {
				t.Fatal(err)
			}
			if got := digest(t, base+".rgba"); got != wantColour {
				t.Errorf("colour digest %s, Java wrote %s", got, wantColour)
			}
			if got := digest(t, base+".depth"); got != wantDepth {
				t.Errorf("depth digest %s, Java wrote %s", got, wantDepth)
			}
			// The PNG holds the same pixels, top-down, and a render without scene files draws them too.
			rgba, err := os.ReadFile(base + ".rgba")
			if err != nil {
				t.Fatal(err)
			}
			plain := filepath.Join(dir, "plain.png")
			if err := Render(scene, view, plain, ""); err != nil {
				t.Fatal(err)
			}
			for _, path := range []string{picture, plain} {
				file, err := os.Open(path)
				if err != nil {
					t.Fatal(err)
				}
				img, err := png.Decode(bufio.NewReader(file))
				file.Close()
				if err != nil {
					t.Fatal(err)
				}
				w, h := view.Width, view.Height
				for y := 0; y < h; y++ {
					for x := 0; x < w; x++ {
						r, g, b, a := img.At(x, y).RGBA()
						at := ((h-1-y)*w + x) * 4
						if byte(r>>8) != rgba[at] || byte(g>>8) != rgba[at+1] || byte(b>>8) != rgba[at+2] || a != 0xFFFF {
							t.Fatalf("%s pixel %d,%d differs from the scene colour", filepath.Base(path), x, y)
						}
					}
				}
			}
		})
	}
}
