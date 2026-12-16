package item

import (
	"errors"
	"image"
	"math"
	"strings"
	"testing"

	"github.com/n1ckoates/agent-minecraft/cli/internal/preview/world"
)

func rgb(img image.Image, x, y int) [3]int {
	r, g, b, _ := img.At(x, y).RGBA()
	return [3]int{int(r >> 8), int(g >> 8), int(b >> 8)}
}

// middle names the colour channel that dominates the middle of a 64x64 render.
func middle(t *testing.T, f fixture, id string, raw bool, view string, cooldown float64, flag bool) byte {
	t.Helper()
	img, err := Render(f.open(t), id, raw, view, 64, 64, nan, nan, cooldown, flag)
	if err != nil {
		t.Fatal(err)
	}
	c := rgb(img, 32, 32)
	switch {
	case c[0] > 2*max(c[1], c[2]):
		return 'r'
	case c[1] > 2*max(c[0], c[2]):
		return 'g'
	case c[2] > 2*max(c[0], c[1]):
		return 'b'
	}
	return '?'
}

func TestSelectsByContextFlagAndCooldown(t *testing.T) {
	f := newFixture(t, t.TempDir())
	for _, c := range []struct {
		view     string
		cooldown float64
		flag     bool
		want     byte
	}{
		{"gui", 0, true, 'b'}, {"turntable", 0, false, 'r'}, {"turntable", 0, true, 'g'},
		{"turntable", .1, false, 'b'}, {"turntable", .59, false, 'b'}, {"turntable", .6, false, 'g'},
		{"turntable", 1, false, 'g'},
	} {
		if got := middle(t, f, "t:state", false, c.view, c.cooldown, c.flag); got != c.want {
			t.Errorf("%s cooldown %v flag %v: %c, want %c", c.view, c.cooldown, c.flag, got, c.want)
		}
	}
}

func TestChildTextureOverridesParent(t *testing.T) {
	if got := middle(t, newFixture(t, t.TempDir()), "t:child", true, "turntable", 0, false); got != 'b' {
		t.Errorf("%c, want b", got)
	}
}

func TestTintsAndMissingTextures(t *testing.T) {
	f := newFixture(t, t.TempDir())
	if got := middle(t, f, "t:tinted_cube", false, "turntable", 0, false); got != 'b' {
		t.Errorf("constant tint: %c, want b", got)
	}
	f.json(t, "models/broken", `{"parent":"t:red","textures":{"all":"t:nowhere"}}`)
	log := capture(t)
	img, err := Render(f.open(t), "t:broken", true, "gui", 180, 180, 0, 0, 0, false)
	if err != nil {
		t.Fatal(err)
	}
	magenta := false
	for i := 0; i < 180*180 && !magenta; i++ {
		c := rgb(img, i%180, i/180)
		magenta = c[0] > 90 && c[1] == 0 && c[2] > 90
	}
	if !magenta {
		t.Error("no checkerboard drawn for a missing texture")
	}
	if !strings.Contains(log.String(), "missing texture 't:nowhere'") {
		t.Errorf("warning %q", log.String())
	}
}

func TestFacesHaveTheRightOrientation(t *testing.T) {
	a := newFixture(t, t.TempDir()).open(t)
	for i, angles := range [][2]float64{{0, 0}, {-90, 0}, {0, 90}} {
		img, err := Render(a, "t:sides", true, "turntable", 64, 64, angles[0], angles[1], 0, false)
		if err != nil {
			t.Fatal(err)
		}
		c := rgb(img, 32, 32)
		if c[i] <= 90 || c[0]+c[1]+c[2] >= 260 {
			t.Errorf("yaw %v pitch %v: %v, want channel %d", angles[0], angles[1], c, i)
		}
	}
	// With no north face the cube is open from behind: back faces are culled.
	img, _ := Render(a, "t:sides", true, "turntable", 64, 64, 180, 0, 0, false)
	if c := rgb(img, 32, 32); abs(float64(c[0]-c[1])) >= 20 || abs(float64(c[1]-c[2])) >= 20 {
		t.Errorf("behind: %v, want the grey backdrop", c)
	}
}

func TestGeneratedSpriteIsExtrudedAndCutOut(t *testing.T) {
	f := newFixture(t, t.TempDir())
	f.texture(t, "t", "red", 16, 16, func(x, y int) uint32 {
		if x < 8 {
			return 0xffff0000
		}
		return 0
	})
	a := f.open(t)
	gui, err := Render(a, "t:red_flat", true, "gui", 200, 200, 0, 0, 0, false)
	if err != nil {
		t.Fatal(err)
	}
	if c := rgb(gui, 60, 100); c[0] <= 200 || c[1] != 0 {
		t.Errorf("art: %v", c)
	}
	if c := rgb(gui, 140, 100); c != [3]int{139, 139, 139} {
		t.Errorf("clear half shows %v, want the slot", c)
	}
	// Edge on, only the one-pixel-deep side remains.
	edge, _ := Render(a, "t:red_flat", true, "turntable", 200, 200, -90, 0, 0, false)
	red := 0
	for x := 0; x < 200; x++ {
		if rgb(edge, x, 100)[1] == 0 {
			red++
		}
	}
	if red <= 5 || red >= 20 {
		t.Errorf("edge is %d pixels", red)
	}
}

func TestTranslucentTexelsBlend(t *testing.T) {
	img, err := Render(newFixture(t, t.TempDir()).open(t), "t:glass", true, "turntable", 64, 64, 0, 0, 0, false)
	if err != nil {
		t.Fatal(err)
	}
	if c := rgb(img, 32, 32); c[0] <= c[1]+30 || c[1] <= 30 {
		t.Errorf("glass: %v", c)
	}
}

func TestAnimatedTextureUsesItsFirstFrame(t *testing.T) {
	// The fixture's mcmeta lists frame 2, which is blue.
	if got := middle(t, newFixture(t, t.TempDir()), "t:anim", true, "turntable", 0, false); got != 'b' {
		t.Errorf("%c, want b", got)
	}
}

func TestEveryViewDrawsTheSubject(t *testing.T) {
	a := newFixture(t, t.TempDir()).open(t)
	for _, view := range Views {
		img, err := Render(a, "t:green", true, view, 160, 90, nan, nan, 0, false)
		if err != nil {
			t.Fatal(err)
		}
		if b := img.Bounds(); b.Dx() != 160 || b.Dy() != 90 {
			t.Errorf("%s: %v", view, b)
		}
		green := 0
		for i := 0; i < 160*90; i++ {
			if c := rgb(img, i%160, i/160); c[1] > 80 && c[0] < 20 && c[2] < 20 {
				green++
			}
		}
		if green <= 100 {
			t.Errorf("%s shows %d green pixels", view, green)
		}
	}
}

func TestFailuresSayWhy(t *testing.T) {
	f := newFixture(t, t.TempDir())
	f.json(t, "items/odd", `{"model":{"type":"special","base":"t:red","model":{"type":"minecraft:banner","color":"red"}}}`)
	f.json(t, "items/unknown", `{"model":{"type":"condition","property":"x:y","on_true":{},"on_false":{}}}`)
	f.json(t, "models/loop", `{"parent":"t:loop"}`)
	f.json(t, "models/bare", `{}`)
	a := f.open(t)
	for _, c := range []struct {
		id, view string
		raw      bool
		kind     error
		says     string
	}{
		{"t:odd", "gui", false, ErrUnsupported, "banner"},
		{"t:unknown", "gui", false, ErrUnsupported, "x:y"},
		{"t:red", "gui", false, ErrNotFound, "raw model"},
		{"t:none", "gui", true, ErrNotFound, "t:none"},
		{"t:loop", "gui", true, nil, "loop"},
		{"t:bare", "gui", true, ErrUnsupported, "nothing to draw"},
		{"t:red", "sideways", true, ErrInvalid, "sideways"},
		{"T:Red", "gui", true, ErrInvalid, "Invalid resource ID"},
	} {
		_, err := Render(a, c.id, c.raw, c.view, 64, 64, 0, 0, 0, false)
		if err == nil || !strings.Contains(err.Error(), c.says) || c.kind != nil && !errors.Is(err, c.kind) {
			t.Errorf("%s in %s: %v, want %v saying %q", c.id, c.view, err, c.kind, c.says)
		}
	}
	for _, bad := range []struct {
		w, h          int
		yaw, cooldown float64
	}{{15, 64, 0, 0}, {64, 4097, 0, 0}, {64, 64, math.Inf(1), 0}, {64, 64, 0, 1.5}, {64, 64, 0, nan}} {
		if _, err := Render(a, "t:red", true, "gui", bad.w, bad.h, bad.yaw, 0, bad.cooldown, false); !errors.Is(err, ErrInvalid) {
			t.Errorf("%+v: %v", bad, err)
		}
	}
}

// The original ItemModelsTest: checkerboard fallbacks must be reported once, not drawn silently.
func TestCheckerboardFallbacksWarnOnce(t *testing.T) {
	f := newFixture(t, t.TempDir())
	model := func(name, textures, face string) {
		f.json(t, "models/"+name, `{"textures":{`+textures+`},"elements":[{"from":[0,0,0],"to":[16,16,16],"faces":{"north":{"texture":"`+face+`"}}}]}`)
	}
	model("ok", `"sheet":"t:red"`, "#sheet")
	model("alias", `"sheet":"t:red"`, "#missing_sheet")
	model("gone", `"sheet":"t:nope"`, "#sheet")
	model("loop2", `"sheet":"#other","other":"#sheet"`, "#sheet")
	a := f.open(t)
	capture(t)
	resolve := func(m *models, id string) (l Layer, err error) {
		defer catch(&err)
		return m.raw(id), nil
	}

	m := newModels(a)
	if _, err := resolve(m, "t:ok"); err != nil || len(m.warnings) != 0 {
		t.Errorf("ok: %v %v", err, m.warnings)
	}
	m = newModels(a)
	l, _ := resolve(m, "t:alias")
	if l.Quads[0].Texture.ARGB[0] != missing().ARGB[0] || len(m.warnings) != 1 ||
		!strings.Contains(m.warnings[0], "#missing_sheet") || !strings.Contains(m.warnings[0], "t:alias") {
		t.Errorf("alias: %v", m.warnings)
	}
	m = newModels(a)
	resolve(m, "t:gone")
	resolve(m, "t:gone")
	resolve(m, "t:loop2")
	if len(m.warnings) != 2 || !strings.Contains(m.warnings[0], "missing texture 't:nope'") || !strings.Contains(m.warnings[1], "cycle") {
		t.Errorf("gone and loop: %v", m.warnings)
	}
}

// extent is the low and high corners over every quad of a model, offset by its prop.
func extent(p world.Prop, quads []world.Quad) [2][3]float64 {
	b := [2][3]float64{{1e9, 1e9, 1e9}, {-1e9, -1e9, -1e9}}
	for _, q := range quads {
		for _, c := range []world.V{q.P, plus(q.P, q.EU), plus(q.P, q.EV), plus(plus(q.P, q.EU), q.EV)} {
			for k, v := range []float32{c.X, c.Y, c.Z} {
				b[0][k] = math.Min(b[0][k], float64(v))
				b[1][k] = math.Max(b[1][k], float64(v))
			}
		}
	}
	for k, o := range []int{p.X, p.Y, p.Z} {
		b[0][k] += float64(o)
		b[1][k] += float64(o)
	}
	return b
}

func plus(a, b world.V) world.V { return world.V{X: a.X + b.X, Y: a.Y + b.Y, Z: a.Z + b.Z} }

func near3(a, b [3]float64) bool {
	for i := range a {
		if math.Abs(a[i]-b[i]) > 1e-5 {
			return false
		}
	}
	return true
}

var nearView = world.View{X: 0, Y: 64, Z: 0, Width: 64, Height: 64, FOV: 70, Distance: 64}

func TestPosesAScaledTurnedBlockDisplay(t *testing.T) {
	capture(t)
	half := []float64{.5, 0, 0, 0, 0, .5, 0, 0, 0, 0, .5, 0, 0, 0, 0, 1}
	blocks := cubeBlocks()
	baked, props := BakeEntities(nil, blocks, []Entity{{Kind: "display", X: 10.25, Y: 64, Z: 10, Yaw: 90,
		Billboard: "fixed", Transformation: half, Light: -1, BlockState: "cube", Context: "none"}}, nearView)
	if len(props) != 1 || props[0] != (world.Prop{Model: 2, X: 10, Y: 64, Z: 10}) {
		t.Fatalf("props %v: entity models follow the block models", props)
	}
	// Ry(-90) puts local x on -x, so the cube spans x 9.75..10.25, z 10..10.5, half a block high.
	b := extent(props[0], baked.Models[2])
	if !near3(b[0], [3]float64{9.75, 64, 10}) || !near3(b[1], [3]float64{10.25, 64.5, 10.5}) {
		t.Errorf("extent %v", b)
	}
	if len(blocks.Models) != 2 || len(baked.Models) != 3 {
		t.Error("the block geometry passed in must not change")
	}
}

func TestBrightnessOverrideTakesTheQuadLight(t *testing.T) {
	capture(t)
	for _, c := range []struct{ light, glow, ao int }{{-1, 0, -1}, {15, 15, -2}, {0xF3, 0xF3, -2}} {
		baked, props := BakeEntities(nil, cubeBlocks(), []Entity{{Kind: "display", Billboard: "fixed",
			Transformation: identityTransform(), Light: c.light, BlockState: "cube"}}, nearView)
		q := baked.Models[props[0].Model][0]
		if q.Glow != c.glow || q.AO != c.ao || q.Cull != -1 {
			t.Errorf("light %d: glow %d ao %d cull %d", c.light, q.Glow, q.AO, q.Cull)
		}
	}
}

func TestSizesPaintingsFromTheirArtAndFacesThemOut(t *testing.T) {
	a := newFixture(t, t.TempDir()).open(t)
	capture(t)
	// An east-facing painting hung on the wall west of x = 5.
	baked, props := BakeEntities(a, cubeBlocks(), []Entity{{Kind: "painting", X: 5.03125, Y: 66.5, Z: 2, Variant: "wide", Facing: 5}}, nearView)
	model := baked.Models[props[0].Model]
	b := extent(props[0], model)
	if !near3(b[0], [3]float64{5, 66, 1}) || !near3(b[1], [3]float64{5.0625, 67, 3}) {
		t.Errorf("extent %v", b)
	}
	if n := model[0].N; !near3([3]float64{float64(n.X), float64(n.Y), float64(n.Z)}, [3]float64{1, 0, 0}) {
		t.Errorf("the art faces %v, want the room", n)
	}
	art := baked.Textures[model[0].Tex]
	if art.W != 32 || art.RGBA[1] != 0 || art.RGBA[3] != 255 {
		t.Errorf("front texture %dx%d", art.W, art.H)
	}
}

func TestTurnsItemDisplaysAndHangsFramedItemsOnTheWall(t *testing.T) {
	a := newFixture(t, t.TempDir()).open(t)
	capture(t)
	stack := &Stack{Model: "t:red_flat"}
	baked, props := BakeEntities(a, cubeBlocks(), []Entity{
		{Kind: "display", X: .5, Y: 64.5, Z: .5, Billboard: "fixed", Transformation: identityTransform(), Light: -1, Item: stack, Context: "none"},
		{Kind: "frame", X: 7.03125, Y: 66.5, Z: 3.5, Facing: 5, Item: stack, Invisible: true}, // east-facing
	}, nearView)
	if len(props) != 2 {
		t.Fatalf("props %v", props)
	}
	item := extent(props[0], baked.Models[props[0].Model])
	if !near3(item[0], [3]float64{0, 64, .5 - 1/32.0}) || !near3(item[1], [3]float64{1, 65, .5 + 1/32.0}) {
		t.Errorf("item display extent %v", item)
	}
	// Half size, flat against the wall face at x = 7, centred on the block face.
	framed := extent(props[1], baked.Models[props[1].Model])
	if !near3(framed[0], [3]float64{7 - 1/64.0, 66.25, 3.25}) || !near3(framed[1], [3]float64{7 + 1/64.0, 66.75, 3.75}) {
		t.Errorf("framed item extent %v", framed)
	}
}

func TestEntitiesDecodeFromTheJavaReader(t *testing.T) {
	if got := BlockStates([]Entity{
		{Kind: "frame", Glow: true},
		{Kind: "frame", Invisible: true},
		{Kind: "frame", Item: &Stack{Model: "minecraft:filled_map"}},
		{Kind: "display", BlockState: "minecraft:stone"},
		{Kind: "display", Item: &Stack{Model: "minecraft:stone"}},
		{Kind: "frame"},
	}); strings.Join(got, " ") != "minecraft:glow_item_frame[map=false] minecraft:item_frame[map=false] minecraft:item_frame[map=true] minecraft:stone" {
		t.Errorf("states %v", got)
	}
	baked, props := BakeEntities(nil, cubeBlocks(), nil, nearView)
	if baked == nil || props != nil {
		t.Error("no entities must return the blocks as they are")
	}
}
