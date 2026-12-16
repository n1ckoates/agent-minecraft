package item

import (
	"bytes"
	"crypto/sha256"
	"encoding/binary"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"image"
	"math"
	"strings"
	"testing"

	"github.com/n1ckoates/agent-minecraft/cli/internal/preview/world"
)

// The Java preview drew renderCases and baked entityCases on the same fixture; these tests
// require the same pixels, warnings and quads. Each product is rounded explicitly where Go could
// fuse a multiply and add, so the match is exact on every architecture, not just close.

type javaRender struct{ sum, err, log string }

type javaBake struct {
	log      string
	props    [][]int
	textures []string
	models   []string
}

func imageSum(img image.Image) string {
	h := sha256.New()
	b := img.Bounds()
	for y := b.Min.Y; y < b.Max.Y; y++ {
		for x := b.Min.X; x < b.Max.X; x++ {
			r, g, bl, _ := img.At(x, y).RGBA()
			h.Write([]byte{byte(r >> 8), byte(g >> 8), byte(bl >> 8)})
		}
	}
	return hex.EncodeToString(h.Sum(nil))[:16]
}

func quadSum(quads [][]float32) string {
	h := sha256.New()
	for _, q := range quads {
		for _, v := range q {
			binary.Write(h, binary.LittleEndian, math.Float32bits(v+0)) // +0 folds -0 into 0
		}
		h.Write([]byte{'|'})
	}
	return hex.EncodeToString(h.Sum(nil))[:16]
}

func quadFields(q world.Quad) []float32 {
	return []float32{q.P.X, q.P.Y, q.P.Z, q.EU.X, q.EU.Y, q.EU.Z, q.EV.X, q.EV.Y, q.EV.Z, q.N.X, q.N.Y, q.N.Z,
		q.U, q.V, q.UU, q.UV, q.VU, q.VV, q.Tint.X, q.Tint.Y, q.Tint.Z, q.Shade,
		float32(q.Tex), float32(q.Cull), float32(q.Glow), float32(q.AO), float32(q.Fluid), float32(q.Facing)}
}

// capture points Log at a buffer for the length of a test.
func capture(t *testing.T) *bytes.Buffer {
	var buf bytes.Buffer
	old := Log
	Log = &buf
	t.Cleanup(func() { Log = old })
	return &buf
}

func TestRendersMatchJava(t *testing.T) {
	a := newFixture(t, t.TempDir()).open(t)
	cases := renderCases()
	if len(cases) != len(javaRenders) {
		t.Fatalf("%d cases but %d Java results", len(cases), len(javaRenders))
	}
	log := capture(t)
	for i, c := range cases {
		want := javaRenders[i]
		log.Reset()
		img, err := Render(a, c.id, c.raw, c.view, 64, 64, c.yaw, c.pitch, c.cooldown, c.flag)
		name := fmt.Sprintf("%d %s %s yaw %v pitch %v", i, c.id, c.view, c.yaw, c.pitch)
		if log.String() != want.log {
			t.Errorf("%s: warnings %q, Java %q", name, log.String(), want.log)
		}
		switch {
		case want.err != "":
			if err == nil || err.Error() != want.err {
				t.Errorf("%s: error %v, Java %q", name, err, want.err)
			}
		case err != nil:
			t.Errorf("%s: %v", name, err)
		case imageSum(img) != want.sum:
			t.Errorf("%s: pixels differ from Java", name)
		}
	}
}

func TestEntitiesMatchJava(t *testing.T) {
	a := newFixture(t, t.TempDir()).open(t)
	log := capture(t)
	for i, c := range entityCases() {
		want := javaBakes[i]
		var entities []Entity
		if err := json.Unmarshal([]byte(c.entities), &entities); err != nil {
			t.Fatal(err)
		}
		log.Reset()
		blocks := cubeBlocks()
		baked, props := BakeEntities(a, blocks, entities, c.view)
		if log.String() != want.log {
			t.Errorf("%s: log\n%s\nJava\n%s", c.name, log.String(), want.log)
		}
		got := [][]int{}
		for _, p := range props {
			got = append(got, []int{p.Model, p.X, p.Y, p.Z})
		}
		if fmt.Sprint(got) != fmt.Sprint(want.props) {
			t.Errorf("%s: props %v, Java %v", c.name, got, want.props)
		}
		var textures []string
		for _, tex := range baked.Textures {
			sum := int64(0)
			for _, b := range tex.RGBA {
				sum = (sum*31 + int64(b)) % 1000000007
			}
			textures = append(textures, fmt.Sprintf("%d %d %t %d", tex.W, tex.H, tex.Partial, sum))
		}
		if strings.Join(textures, ",") != strings.Join(want.textures, ",") {
			t.Errorf("%s: textures %v, Java %v", c.name, textures, want.textures)
		}
		var models []string
		for _, m := range baked.Models {
			var fields [][]float32
			for _, q := range m {
				fields = append(fields, quadFields(q))
			}
			models = append(models, quadSum(fields))
		}
		if len(models) != len(want.models) {
			t.Errorf("%s: %d models, Java %d", c.name, len(models), len(want.models))
			continue
		}
		for k := range models {
			if models[k] != want.models[k] {
				t.Errorf("%s: model %d (%d quads) differs from Java", c.name, k, len(baked.Models[k]))
			}
		}
		if len(baked.Models[0]) != len(blocks.Models[0]) || &baked.Models[0][0] != &blocks.Models[0][0] {
			t.Errorf("%s: block models were not carried over", c.name)
		}
	}
}
