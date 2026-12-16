package world

import (
	"archive/zip"
	"bytes"
	"image"
	"image/png"
	"math"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"testing"

	"github.com/n1ckoates/agent-minecraft/cli/internal/preview/assets"
)

// The tests use a tiny made-up client, so they need no Mojang files.

const bakeTestFaces = `"faces":{"down":{"texture":"#all"},"up":{"texture":"#all"},"north":{"texture":"#all"},` +
	`"south":{"texture":"#all"},"west":{"texture":"#all"},"east":{"texture":"#all","cullface":"east"}}`

func bakeTestClient(t *testing.T, extra map[string]string) string {
	t.Helper()
	grey := image.NewGray(image.Rect(0, 0, 2, 4))
	grey.Pix[0] = 100
	var picture bytes.Buffer
	if err := png.Encode(&picture, grey); err != nil {
		t.Fatal(err)
	}
	files := map[string]string{
		"textures/block/a.png":        picture.String(),
		"textures/block/a.png.mcmeta": `{"animation":{}}`,
		"models/block/cube.json":      `{"elements":[{"from":[0,0,0],"to":[16,16,16],` + bakeTestFaces + `}]}`,
		"models/block/half.json": `{"textures":{"all":"block/a"},"elements":[{"from":[0,0,0],"to":[16,8,16],` +
			bakeTestFaces + `}]}`,
		"models/block/full.json": `{"parent":"block/cube","textures":{"all":"block/a"}}`,
		"blockstates/full.json": `{"variants":{"":[{"model":"block/full","weight":3},` +
			`{"model":"block/full","y":90}]}}`,
		"blockstates/test_slab.json": `{"variants":{"type=top":{"model":"block/half","x":180},` +
			`"type=bottom":{"model":"block/half","y":90}}}`,
		"blockstates/multi.json": `{"multipart":[{"when":{"a":"1|2"},"apply":{"model":"block/half"}},` +
			`{"when":{"OR":[{"b":true},{"a":"2"}]},"apply":{"model":"block/full"}}]}`,
	}
	for name, text := range extra {
		files[name] = text
	}
	jar := filepath.Join(t.TempDir(), "client.jar")
	out, err := os.Create(jar)
	if err != nil {
		t.Fatal(err)
	}
	zw := zip.NewWriter(out)
	for name, text := range files {
		w, err := zw.Create("assets/minecraft/" + name)
		if err != nil {
			t.Fatal(err)
		}
		w.Write([]byte(text))
	}
	if err := zw.Close(); err != nil {
		t.Fatal(err)
	}
	out.Close()
	return jar
}

func bakeTest(t *testing.T, extra map[string]string, defaults map[string]string, states ...string) (*Baked, string, error) {
	t.Helper()
	a, err := assets.Open(bakeTestClient(t, extra), "")
	if err != nil {
		t.Fatal(err)
	}
	defer a.Close()
	var warnings bytes.Buffer
	baked, err := BakeTo(&warnings, a, states, defaults)
	return baked, warnings.String(), err
}

func bakeOK(t *testing.T, states ...string) *Baked {
	t.Helper()
	baked, _, err := bakeTest(t, nil, nil, states...)
	if err != nil {
		t.Fatal(err)
	}
	return baked
}

func TestBakeInheritsModelsAndKeepsWeights(t *testing.T) {
	baked := bakeOK(t, "minecraft:full", "full")
	state := baked.States["minecraft:full"]
	if state.Opaque != 1 || state.Block != 63 {
		t.Fatalf("opaque %d block %d", state.Opaque, state.Block)
	}
	var weights []int
	for _, choice := range state.Parts[0] {
		weights = append(weights, choice.Weight)
	}
	if !slices.Equal(weights, []int{3, 1}) {
		t.Fatalf("weights %v", weights)
	}
	if state.Name != baked.States["full"].Name {
		t.Fatal("one block got two names")
	}
}

func TestBakeReadsGreyscaleWithoutGammaAndCropsAnimation(t *testing.T) {
	texture := bakeOK(t, "full").Textures[0]
	if texture.H != 2 || texture.RGBA[0] != 100 || len(texture.RGBA) != 16 {
		t.Fatalf("texture %dx%d first %d length %d", texture.W, texture.H, texture.RGBA[0], len(texture.RGBA))
	}
}

func TestBakeRotatesGeometryCullingAndCoverage(t *testing.T) {
	baked := bakeOK(t, "test_slab[type=bottom]", "test_slab[type=top]")
	bottom := baked.States["test_slab[type=bottom]"]
	if bottom.Block != 1 || baked.States["test_slab[type=top]"].Block != 2 {
		t.Fatalf("blocks %d %d", bottom.Block, baked.States["test_slab[type=top]"].Block)
	}
	for _, q := range baked.Models[bottom.Parts[0][0].Model] {
		if q.Cull >= 0 {
			if q.Cull != 3 || q.Facing != 3 { // east turned a quarter clockwise is south
				t.Fatalf("cull %d facing %d", q.Cull, q.Facing)
			}
			return
		}
	}
	t.Fatal("no culled face")
}

func TestBakeSelectsMultipartAndFluids(t *testing.T) {
	baked := bakeOK(t, "multi[a=1,b=false]", "multi[a=2,b=false]", "multi[a=0,b=false,waterlogged=true]", "air")
	if n := bakeTestQuads(baked, "multi[a=1,b=false]"); n != 6 {
		t.Fatalf("a=1 has %d quads", n)
	}
	if n := bakeTestQuads(baked, "multi[a=2,b=false]"); n != 12 {
		t.Fatalf("a=2 has %d quads", n)
	}
	wet := baked.States["multi[a=0,b=false,waterlogged=true]"]
	if len(wet.Parts) != 0 || wet.Fluid != 1 || len(baked.Models[wet.Open]) != 7 {
		t.Fatalf("wet %+v", wet)
	}
	if baked.States["air"].Open != -1 {
		t.Fatal("air has a fluid")
	}
}

func bakeTestQuads(baked *Baked, state string) int {
	n := 0
	for _, part := range baked.States[state].Parts {
		n += len(baked.Models[part[0].Model])
	}
	return n
}

func TestBakeKeepsVariantOrderAndDefaults(t *testing.T) {
	extra := map[string]string{
		// The first matching variant wins, so document order matters.
		"blockstates/ordered.json": `{"variants":{"z=1":{"model":"block/half"},"":{"model":"block/full"}}}`,
	}
	baked, warnings, err := bakeTest(t, extra, map[string]string{"ordered": "z=1"}, "ordered", "ordered[z=2]")
	if err != nil {
		t.Fatal(err)
	}
	if n := bakeTestQuads(baked, "ordered"); n != 6 || baked.States["ordered"].Block != 0 {
		t.Fatalf("default state baked %d quads", n)
	}
	if baked.States["ordered[z=2]"].Opaque != 1 {
		t.Fatal("explicit property did not override the default")
	}
	if warnings != "" {
		t.Fatalf("unexpected warnings %q", warnings)
	}
}

func TestBakeReportsApproximationsAndMissingAssets(t *testing.T) {
	baked, warnings, err := bakeTest(t, nil, nil, "chest[facing=east,type=left]", "nowhere", "oak_leaves")
	if err != nil {
		t.Fatal(err)
	}
	for _, line := range []string{
		"preview: no exact model for nowhere\n",
		"preview: no exact model for texture entity/chest/normal_left\n",
		"preview: no exact model for texture missing\n",
	} {
		if !strings.Contains(warnings, line) {
			t.Errorf("warnings lack %q:\n%s", line, warnings)
		}
	}
	chest := baked.States["chest[facing=east,type=left]"]
	if n := len(baked.Models[chest.Parts[0][0].Model]); n != 18 {
		t.Fatalf("chest has %d quads", n)
	}
	if baked.States["nowhere"].Name == chest.Name {
		t.Fatal("names collide")
	}
}

func TestBakeErrors(t *testing.T) {
	extra := map[string]string{
		"blockstates/broken.json": `{"variants":{"":{"model":"block/bad"}}}`,
		"models/block/bad.json":   `{"elements":[{"from":[0,0],"to":[16,16,16],"faces":{}}]}`,
		"blockstates/junk.json":   `{"variants":`,
	}
	for state, want := range map[string]string{
		"full[":   "cannot bake block state full[: Missing ]",
		"full[a]": "cannot bake block state full[a]: expected property=value, not a",
		"Upper":   "cannot bake block state Upper: Invalid resource ID: Upper",
		"broken":  "cannot bake block state broken: expected 3 numbers, not 2",
		"junk":    "invalid JSON in blockstates/minecraft:junk: unexpected EOF",
	} {
		_, _, err := bakeTest(t, extra, nil, state)
		if err == nil || err.Error() != want {
			t.Errorf("%s: got %v, want %s", state, err, want)
		}
	}
}

func TestParseDefaults(t *testing.T) {
	got, err := ParseDefaults(strings.NewReader("# made\noak_stairs=facing=north,half=bottom\n\nlight=level=15\n"))
	if err != nil {
		t.Fatal(err)
	}
	if got["oak_stairs"] != "facing=north,half=bottom" || got["light"] != "level=15" || len(got) != 2 {
		t.Fatalf("%v", got)
	}
	if _, err := ParseDefaults(strings.NewReader("oops\n")); err == nil {
		t.Fatal("accepted a line without =")
	}
}

// Values from Java's StrictMath, which math.Sin and math.Cos miss by a bit
// for some of these angles.
func TestBakeSinCosMatchStrictMath(t *testing.T) {
	for _, c := range [][3]uint64{
		{0x3fe921fb54442d18, 0x3fe6a09e667f3bcc, 0x3fe6a09e667f3bcd}, // 45°
		{0x4002d97c7f3321d2, 0x3fe6a09e667f3bcd, 0xbfe6a09e667f3bcc}, // 135°
		{0xbfd921fb54442d18, 0xbfd87de2a6aea963, 0x3fed906bcf328d46}, // -22.5°
		{0x4012d97c7f3321d2, 0xbff0000000000000, 0xbcaa79394c9e8a0a}, // 270°
		{0x40178fdb9effea47, 0xbfd87de2a6aea95f, 0x3fed906bcf328d47}, // 337.5°
		{0x402921fb54442d18, 0xbcc1a62633145c07, 0x3ff0000000000000}, // 720°
		{0xc0e7f1a356a3883e, 0xbf8f8bbd0f700ac9, 0xbfefff073334a467},
		{0x412921fb33333333, 0xbfb0858be515492b, 0x3fefeeebfee47670},
	} {
		x := math.Float64frombits(c[0])
		if s, k := math.Float64bits(bakeSin(x)), math.Float64bits(bakeCos(x)); s != c[1] || k != c[2] {
			t.Errorf("%v: sin %x cos %x, want %x %x", x, s, k, c[1], c[2])
		}
	}
}
