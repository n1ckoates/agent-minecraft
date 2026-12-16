package item

import (
	"archive/zip"
	"image"
	"image/color"
	"image/png"
	"math"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/n1ckoates/agent-minecraft/cli/internal/preview/assets"
	"github.com/n1ckoates/agent-minecraft/cli/internal/preview/world"
)

// The fixture is a tiny made-up pack over an empty client JAR, so no game assets are needed. Its
// textures are patterns, so a face drawn mirrored, turned or with the wrong texels shows up.

type fixture struct{ dir string }

func (f fixture) client() string { return filepath.Join(f.dir, "client.jar") }
func (f fixture) pack() string   { return filepath.Join(f.dir, "pack") }

func newFixture(t testing.TB, dir string) fixture {
	t.Helper()
	f := fixture{dir}
	out, err := os.Create(f.client())
	if err != nil {
		t.Fatal(err)
	}
	z := zip.NewWriter(out)
	if _, err := z.Create("empty"); err != nil {
		t.Fatal(err)
	}
	if err := z.Close(); err != nil {
		t.Fatal(err)
	}
	out.Close()

	solid := func(c uint32) func(x, y int) uint32 { return func(int, int) uint32 { return c } }
	for name, c := range map[string]uint32{"red": 0xffff0000, "green": 0xff00ff00, "blue": 0xff0000ff, "glass": 0x80ff0000, "white": 0xffffffff} {
		f.texture(t, "t", name, 16, 16, solid(c))
	}
	grad := func(x, y int) uint32 { return 0xff000000 | uint32(x*16+8)<<16 | uint32(y*16+8)<<8 | uint32((x^y)*16) }
	f.texture(t, "t", "grad", 16, 16, grad)
	f.texture(t, "t", "sprite", 16, 16, func(x, y int) uint32 {
		switch {
		case y == 13 && x >= 3 && x < 13:
			return 0x80ffff00 // a translucent seam
		case x >= 3 && x < 13 && y >= 2 && y < 13 && !(x > 8 && y > 8):
			return 0xff000000 | uint32(200-x*8)<<16 | uint32(40+y*12)<<8 | 60
		}
		return 0
	})
	f.texture(t, "t", "sprite2", 16, 16, func(x, y int) uint32 {
		if x >= 6 && x < 10 && y >= 4 && y < 8 {
			return 0xffd0d0d0
		}
		return 0
	})
	f.texture(t, "t", "anim", 16, 48, func(x, y int) uint32 {
		return []uint32{0xffff0000, 0xff00ff00, 0xff3050ff}[y/16] ^ uint32(x&1)*0x202020
	})
	f.write(t, "assets/t/textures/anim.png.mcmeta", `{"animation":{"frames":[{"index":2,"time":3},0]}}`)
	f.grey(t, "assets/t/textures/grey.png")
	f.palette(t, "assets/t/textures/palette.png")
	f.texture(t, "minecraft", "colormap/grass", 16, 16, func(x, y int) uint32 { return 0xff000000 | uint32(x*16)<<16 | uint32(255-y*8)<<8 | 30 })
	pattern := func(seed int) func(x, y int) uint32 {
		return func(x, y int) uint32 {
			return 0xff000000 | uint32((x*4+seed)&255)<<16 | uint32((y*4+seed*3)&255)<<8 | uint32(((x/4+y/4)*40+seed)&255)
		}
	}
	f.texture(t, "minecraft", "entity/chest/normal", 64, 64, pattern(10))
	f.texture(t, "minecraft", "entity/shulker/shulker", 64, 64, pattern(30))
	f.texture(t, "minecraft", "entity/player/wide/steve", 64, 64, pattern(50))
	f.texture(t, "minecraft", "entity/zombie/zombie", 64, 64, func(x, y int) uint32 {
		if x >= 32 && y < 16 && (x+y)%3 != 0 { // a hat layer with holes
			return 0
		}
		return pattern(70)(x, y)
	})
	f.texture(t, "minecraft", "entity/skeleton/skeleton", 64, 32, pattern(90))
	f.texture(t, "minecraft", "entity/shield/shield_base_nopattern", 64, 64, pattern(110))
	f.texture(t, "minecraft", "entity/trident/trident", 32, 32, pattern(130))
	f.texture(t, "minecraft", "painting/back", 16, 16, pattern(150))
	f.texture(t, "minecraft", "painting/wide", 32, 16, grad2(32, 16))

	cube := func(name, texture string, extra string) {
		faces := []string{}
		for _, side := range faceNames {
			faces = append(faces, `"`+side+`":{"texture":"#all","tintindex":0}`)
		}
		f.json(t, "models/"+name, `{"textures":{"all":"`+texture+`"},`+extra+`"elements":[{"from":[0,0,0],"to":[16,16,16],"faces":{`+strings.Join(faces, ",")+`}}]}`)
	}
	for _, c := range []string{"red", "green", "blue", "glass", "white"} {
		cube(c, "t:"+c, "")
	}
	blockDisplay := `"display":{"gui":{"rotation":[30,225,0],"scale":[0.625,0.625,0.625]},"thirdperson_righthand":{"rotation":[75,45,0],"translation":[0,2.5,0],"scale":[0.375,0.375,0.375]},` +
		`"firstperson_righthand":{"rotation":[0,45,0],"scale":[0.4,0.4,0.4]},"head":{"translation":[0,-4,0]},"fixed":{"scale":[0.5,0.5,0.5]}},`
	cube("grad", "t:grad", blockDisplay)
	cube("grey", "t:grey", "")
	cube("anim", "t:anim", "")
	f.json(t, "models/sides", `{"textures":{"r":"t:red","g":"t:green","b":"t:blue"},"elements":[{"from":[0,0,0],"to":[16,16,16],"faces":{`+
		`"south":{"texture":"#r"},"east":{"texture":"g"},"up":{"texture":"#b"}}}]}`)
	f.json(t, "models/child", `{"parent":"t:red","textures":{"all":{"sprite":"t:blue"}}}`)
	f.json(t, "models/inherits", `{"parent":"t:grad","gui_light":"front","textures":{"all":"t:palette"}}`)
	f.json(t, "models/rotated", `{"textures":{"a":"t:grad","b":"#a"},"display":{"gui":{"rotation":[30,135,0],"scale":[0.6,0.6,0.6]}},"elements":[`+
		`{"from":[2,0,2],"to":[14,6,14],"faces":{"up":{"texture":"#a","uv":[0,0,8,16],"rotation":90},"north":{"texture":"#b","tintindex":1},"south":{"texture":"#a","rotation":180},"west":{"texture":"#a","uv":[16,0,0,16]},"east":{"texture":"#a","rotation":270}}},`+
		`{"from":[4,6,4],"to":[12,14,12],"rotation":{"angle":22.5,"axis":"y","origin":[8,8,8],"rescale":true},"light_emission":10,"shade_direction_override":"up",`+
		`"faces":{"north":{"texture":"#a","tintindex":0},"south":{"texture":"#a"},"east":{"texture":"#a"},"west":{"texture":"#a"},"up":{"texture":"#a"}}},`+
		`{"from":[7,14,7],"to":[9,18,9],"rotation":{"x":-30,"z":15,"origin":[8,14,8]},"faces":{"north":{"texture":"#a"},"south":{"texture":"#a"},"east":{"texture":"#a"},"west":{"texture":"#a"},"up":{"texture":"#missing"}}}]}`)
	handheld := `"display":{"thirdperson_righthand":{"rotation":[0,-90,55],"translation":[0,4,0.5],"scale":[0.85,0.85,0.85]},` +
		`"firstperson_righthand":{"rotation":[0,-90,25],"translation":[1.13,3.2,1.13],"scale":[0.68,0.68,0.68]},"head":{"rotation":[0,180,0],"translation":[0,13,7]},` +
		`"ground":{"translation":[0,2,0],"scale":[0.5,0.5,0.5]},"fixed":{"rotation":[0,180,0]}}`
	f.json(t, "models/flat", `{"parent":"builtin/generated","textures":{"layer0":"t:sprite","layer1":"t:sprite2"},`+handheld+`}`)
	f.json(t, "models/red_flat", `{"parent":"builtin/generated","textures":{"layer0":"t:red"}}`)
	f.json(t, "models/palette_flat", `{"parent":"t:flat","textures":{"layer0":"t:palette","layer1":"t:nowhere"}}`)
	f.json(t, "models/chest_base", `{"textures":{"particle":"t:grad"},"display":{"gui":{"rotation":[30,45,0],"scale":[0.625,0.625,0.625]},"head":{"rotation":[0,180,0],"translation":[0,-4,0]}}}`)
	f.json(t, "models/head_base", `{"display":{"gui":{"rotation":[30,45,0],"translation":[0,3,0]},"thirdperson_righthand":{"rotation":[45,45,0],"translation":[0,3,2],"scale":[0.5,0.5,0.5]}}}`)
	f.json(t, "models/oversized", `{"parent":"t:grad","display":{"gui":{"rotation":[30,225,0],"scale":[1.6,1.6,1.6]}}}`)

	model := func(name string) string { return `{"type":"minecraft:model","model":"t:` + name + `"}` }
	f.json(t, "items/state", `{"model":{"type":"select","property":"display_context","cases":[{"when":["gui","fixed"],"model":`+model("blue")+
		`}],"fallback":{"type":"minecraft:condition","property":"minecraft:custom_model_data","on_true":`+model("green")+
		`,"on_false":{"type":"range_dispatch","property":"cooldown","fallback":`+model("red")+
		`,"entries":[{"threshold":0.6,"model":`+model("green")+`},{"threshold":0.1,"model":`+model("blue")+`}]}}}}`)
	f.json(t, "items/tinted", `{"model":{"type":"model","model":"t:flat","tints":[{"type":"constant","value":[0.2,0.5,1]},{"type":"grass","temperature":0.8,"downfall":0.4}]}}`)
	f.json(t, "items/tinted_cube", `{"model":{"type":"model","model":"t:white","tints":[{"type":"constant","value":255}]}}`)
	f.json(t, "items/flat", `{"model":{"type":"model","model":"t:flat","tints":[{"type":"dye","default":-1}]}}`)
	f.json(t, "items/red_flat", `{"model":{"type":"model","model":"t:red_flat"}}`)
	f.json(t, "items/grad", `{"model":`+model("grad")+`}`)
	f.json(t, "items/rotated", `{"model":{"type":"model","model":"t:rotated","tints":[{"type":"constant","value":16744576},{"type":"potion","default":[1,0.2,0.2]}]}}`)
	f.json(t, "items/composite", `{"model":{"type":"composite","transformation":{"translation":[0.1,0,0],"left_rotation":{"angle":0.5,"axis":[0,1,0]},"scale":[1,0.8,1],"right_rotation":[0,0,0.2,1]},`+
		`"models":[`+model("grad")+`,{"type":"model","model":"t:flat","transformation":[0.5,0,0,0.6, 0,0.5,0,0.5, 0,0,0.5,0.9, 0,0,0,1]},{"type":"empty"},{"type":"bundle/selected_item"}]}}`)
	f.json(t, "items/count", `{"model":{"type":"range_dispatch","property":"count","normalize":false,"entries":[{"threshold":1,"model":`+model("green")+`},{"threshold":2,"model":`+model("red")+`}]}}`)
	f.json(t, "items/selects", `{"model":{"type":"select","property":"minecraft:main_hand","cases":[{"when":"left","model":`+model("red")+`},{"when":"right","model":{"type":"select","property":"trim_material","cases":[{"when":"gold","model":`+model("red")+`}],"fallback":`+model("anim")+`}}]}}`)
	f.json(t, "items/chest", `{"model":{"type":"special","base":"t:chest_base","model":{"type":"minecraft:chest","texture":"minecraft:normal"}}}`)
	f.json(t, "items/shulker", `{"model":{"type":"special","base":"t:chest_base","model":{"type":"shulker_box","texture":"shulker"}}}`)
	f.json(t, "items/zombie", `{"model":{"type":"special","base":"t:head_base","model":{"type":"minecraft:head","kind":"zombie"}}}`)
	f.json(t, "items/skeleton", `{"model":{"type":"special","base":"t:head_base","model":{"type":"head","kind":"skeleton"}}}`)
	f.json(t, "items/player", `{"model":{"type":"special","base":"t:head_base","model":{"type":"player_head"}}}`)
	f.json(t, "items/shield", `{"model":{"type":"special","base":"t:head_base","model":{"type":"shield"}}}`)
	f.json(t, "items/trident", `{"model":{"type":"special","base":"t:head_base","model":{"type":"trident"}}}`)
	f.json(t, "items/oversized", `{"oversized_in_gui":true,"model":`+model("oversized")+`}`)
	return f
}

func grad2(w, h int) func(x, y int) uint32 {
	return func(x, y int) uint32 { return 0xff000000 | uint32(x*255/w)<<16 | uint32(y*255/h)<<8 | 0x40 }
}

func (f fixture) write(t testing.TB, path, text string) {
	t.Helper()
	file := filepath.Join(f.pack(), path)
	if err := os.MkdirAll(filepath.Dir(file), 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(file, []byte(text), 0o644); err != nil {
		t.Fatal(err)
	}
}

func (f fixture) json(t testing.TB, path, text string) {
	f.write(t, "assets/t/"+path+".json", text)
}

func (f fixture) png(t testing.TB, path string, img image.Image) {
	t.Helper()
	file := filepath.Join(f.pack(), path)
	if err := os.MkdirAll(filepath.Dir(file), 0o755); err != nil {
		t.Fatal(err)
	}
	out, err := os.Create(file)
	if err != nil {
		t.Fatal(err)
	}
	defer out.Close()
	if err := png.Encode(out, img); err != nil {
		t.Fatal(err)
	}
}

func (f fixture) texture(t testing.TB, namespace, name string, w, h int, argb func(x, y int) uint32) {
	img := image.NewNRGBA(image.Rect(0, 0, w, h))
	for y := 0; y < h; y++ {
		for x := 0; x < w; x++ {
			c := argb(x, y)
			img.SetNRGBA(x, y, color.NRGBA{uint8(c >> 16), uint8(c >> 8), uint8(c), uint8(c >> 24)})
		}
	}
	f.png(t, "assets/"+namespace+"/textures/"+name+".png", img)
}

func (f fixture) grey(t testing.TB, path string) {
	img := image.NewGray(image.Rect(0, 0, 16, 16))
	for i := range img.Pix {
		img.Pix[i] = uint8(i % 16 * 12)
	}
	f.png(t, path, img)
}

func (f fixture) palette(t testing.TB, path string) {
	pal := color.Palette{color.NRGBA{0, 0, 0, 0}, color.NRGBA{250, 120, 20, 255}, color.NRGBA{20, 120, 250, 255}, color.NRGBA{255, 255, 255, 140}}
	img := image.NewPaletted(image.Rect(0, 0, 16, 16), pal)
	for i := range img.Pix {
		x, y := i%16, i/16
		switch {
		case x < 2 || y < 2:
			img.Pix[i] = 0
		case y > 12:
			img.Pix[i] = 3
		default:
			img.Pix[i] = uint8(1 + (x+y)%2)
		}
	}
	f.png(t, path, img)
}

func (f fixture) open(t testing.TB) *assets.Assets {
	t.Helper()
	a, err := assets.Open(f.client(), f.pack())
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { a.Close() })
	return a
}

// renderCase is one Render call in the parity table.
type renderCase struct {
	id                   string
	raw                  bool
	view                 string
	yaw, pitch, cooldown float64
	flag                 bool
}

var nan = math.NaN()

func renderCases() []renderCase {
	var out []renderCase
	for _, id := range []string{"t:grad", "t:flat", "t:tinted", "t:rotated", "t:composite", "t:chest", "t:zombie"} {
		for _, view := range Views {
			out = append(out, renderCase{id, false, view, nan, nan, 0, false})
		}
	}
	for _, id := range []string{"t:shulker", "t:skeleton", "t:player", "t:shield", "t:trident", "t:selects", "t:count", "t:oversized", "t:red_flat"} {
		out = append(out, renderCase{id, false, "gui", nan, nan, 0, false}, renderCase{id, false, "turntable", nan, nan, 0, false})
	}
	out = append(out,
		renderCase{"t:skeleton", false, "head", nan, nan, 0, false},
		renderCase{"t:state", false, "turntable", 0, 0, .6, false},
		renderCase{"t:state", false, "turntable", 120, -30, 0, true},
		renderCase{"t:tinted_cube", false, "turntable", 33, 44, 0, false},
		renderCase{"t:block/sides", true, "turntable", 0, 0, 0, false},
		renderCase{"t:sides", true, "turntable", -90, 0, 0, false},
		renderCase{"t:sides", true, "turntable", 0, 90, 0, false},
		renderCase{"t:sides", true, "turntable", 180, 0, 0, false},
		renderCase{"t:child", true, "gui", 0, 0, 0, false},
		renderCase{"t:inherits", true, "gui", 0, 0, 0, false},
		renderCase{"t:inherits", true, "turntable", nan, nan, 0, false},
		renderCase{"t:glass", true, "turntable", 20, 30, 0, false},
		renderCase{"t:grey", true, "turntable", nan, nan, 0, false},
		renderCase{"t:anim", true, "turntable", nan, nan, 0, false},
		renderCase{"t:palette_flat", true, "gui", 0, 0, 0, false},
		renderCase{"t:palette_flat", true, "turntable", -70, 15, 0, false},
		renderCase{"t:flat", true, "turntable", 210, -20, 0, false},
		renderCase{"t:rotated", true, "turntable", 150, 60, 0, false},
	)
	return out
}

// The block geometry entity tests bake against: one white cube state and thin frame states.
func cubeBlocks() *world.Baked {
	face := func(p, eu, ev, n world.V, facing int) world.Quad {
		return world.Quad{P: p, EU: eu, EV: ev, N: n, UU: 1, VV: 1, Tint: world.V{X: 1, Y: 1, Z: 1}, Shade: 1, Cull: -1, AO: 1, Facing: facing}
	}
	v := func(x, y, z float32) world.V { return world.V{X: x, Y: y, Z: z} }
	cube := []world.Quad{
		face(v(0, 0, 0), v(1, 0, 0), v(0, 0, 1), v(0, -1, 0), 0),
		face(v(0, 1, 0), v(1, 0, 0), v(0, 0, 1), v(0, 1, 0), 1),
		face(v(0, 0, 0), v(1, 0, 0), v(0, 1, 0), v(0, 0, -1), 2),
		face(v(0, 0, 1), v(1, 0, 0), v(0, 1, 0), v(0, 0, 1), 3),
		face(v(0, 0, 0), v(0, 0, 1), v(0, 1, 0), v(-1, 0, 0), 4),
		face(v(1, 0, 0), v(0, 0, 1), v(0, 1, 0), v(1, 0, 0), 5),
	}
	// A frame board 1/16 deep at the back of its cell, shaded like the block renderer would.
	frame := []world.Quad{
		{P: v(.125, .125, 1), EU: v(.75, 0, 0), EV: v(0, .75, 0), N: v(0, 0, 1), UU: 1, VV: 1, Tint: v(1, 1, 1), Shade: .8, Cull: -1, AO: 1, Facing: 3},
		{P: v(.125, .125, .9375), EU: v(0, .75, 0), EV: v(.75, 0, 0), N: v(0, 0, -1), UU: 1, VV: 1, Tint: v(1, 1, 1), Shade: .8, Cull: -1, AO: 1, Facing: 2},
		{P: v(.125, .875, .9375), EU: v(.75, 0, 0), EV: v(0, 0, .0625), N: v(0, 1, 0), UU: 1, VV: 1, Tint: v(1, .5, 1), Shade: .9, Tex: 0, Cull: -1, Glow: 3, AO: 1, Facing: 1},
	}
	states := map[string]world.State{
		"cube":                                 {Block: 63, Opaque: 1, Open: -1, Full: -1, Parts: [][]world.Choice{{{Weight: 1, Model: 0}}}},
		"minecraft:item_frame[map=false]":      {Open: -1, Full: -1, Parts: [][]world.Choice{{{Weight: 1, Model: 1}}, {}}},
		"minecraft:glow_item_frame[map=false]": {Open: -1, Full: -1, Parts: [][]world.Choice{{{Weight: 3, Model: 1}, {Weight: 1, Model: 0}}}},
	}
	return &world.Baked{
		Textures: []world.Texture{{W: 1, H: 1, RGBA: []byte{255, 255, 255, 255}}},
		Models:   [][]world.Quad{cube, frame},
		States:   states,
	}
}

func identityTransform() []float64 { return []float64{1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1} }

// entityCase is one bake in the parity table, with entities as the Java reader serialises them.
type entityCase struct {
	name     string
	view     world.View
	entities string
}

func entityCases() []entityCase {
	view := world.View{X: .5, Y: 65, Z: -3, Yaw: 30, Pitch: 20, Width: 64, Height: 64, FOV: 70, Distance: 64}
	return []entityCase{
		{"blocks", view, `[
			{"kind":"display","x":10.25,"y":64,"z":10,"yaw":90,"pitch":0,"billboard":"fixed","transformation":[0.5,0,0,0,0,0.5,0,0,0,0,0.5,0,0,0,0,1],"light":-1,"blockState":"cube","context":"none"},
			{"kind":"display","x":-3000.5,"y":70.75,"z":2,"yaw":-35.5,"pitch":12,"billboard":"center","transformation":[1,0.2,0,0.1,0,0.9,0.3,0,-0.1,0,1.2,0.25,0,0,0,1],"light":15,"blockState":"cube","context":"none"},
			{"kind":"display","x":1,"y":2,"z":3,"yaw":0,"pitch":0,"billboard":"vertical","transformation":[1,0,0,0,0,1,0,0,0,0,1,0,0,0,0,1],"light":-1,"blockState":"unbaked","context":"none"}]`},
		{"items", view, `[
			{"kind":"display","x":0.5,"y":64.5,"z":0.5,"yaw":0,"pitch":0,"billboard":"fixed","transformation":[1,0,0,0,0,1,0,0,0,0,1,0,0,0,0,1],"light":-1,"item":{"model":"t:red_flat","flag":false},"context":"none"},
			{"kind":"display","x":4.2,"y":66.1,"z":-7.9,"yaw":45,"pitch":-20,"billboard":"horizontal","transformation":[0.8,0,0,0,0,0.8,0,0.2,0,0,0.8,0,0,0,0,1],"light":200,"item":{"model":"t:rotated","flag":true},"context":"thirdperson_lefthand"},
			{"kind":"display","x":2,"y":65,"z":2,"yaw":10,"pitch":0,"billboard":"fixed","transformation":[1,0,0,0,0,1,0,0,0,0,1,0,0,0,0,1],"light":-1,"item":{"model":"t:zombie","flag":false},"context":"head"},
			{"kind":"display","x":2,"y":65,"z":2,"yaw":10,"pitch":0,"billboard":"fixed","transformation":[1,0,0,0,0,1,0,0,0,0,1,0,0,0,0,1],"light":-1,"item":{"model":"t:nothing","flag":false},"context":"none"}]`},
		{"frames", view, `[
			{"kind":"frame","x":7.03125,"y":66.5,"z":3.5,"facing":5,"item":{"model":"t:red_flat","flag":false},"rotation":0,"invisible":true,"glow":false},
			{"kind":"frame","x":1.5,"y":66.96875,"z":3.5,"facing":0,"item":{"model":"t:flat","flag":false},"rotation":3,"invisible":false,"glow":true},
			{"kind":"frame","x":1.5,"y":64.03125,"z":8.5,"facing":1,"item":{"model":"t:grad","flag":false},"rotation":1,"invisible":false,"glow":false},
			{"kind":"frame","x":-2.5,"y":64.5,"z":5.96875,"facing":2,"rotation":0,"invisible":false,"glow":false},
			{"kind":"frame","x":-2.5,"y":64.5,"z":5.03125,"facing":3,"item":{"model":"minecraft:filled_map","flag":false},"rotation":0,"invisible":true,"glow":false},
			{"kind":"frame","x":3.03125,"y":64.5,"z":5.5,"facing":4,"item":{"model":"t:chest","flag":false},"rotation":6,"invisible":false,"glow":false}]`},
		{"paintings", view, `[
			{"kind":"painting","x":5.03125,"y":66.5,"z":2,"variant":"wide","facing":5},
			{"kind":"painting","x":0.5,"y":66,"z":9.96875,"variant":"minecraft:wide","facing":2},
			{"kind":"painting","x":-1,"y":65.5,"z":0.03125,"variant":"t:unknown","facing":3},
			{"kind":"painting","x":-1,"y":65.5,"z":0.03125,"variant":"Bad Name","facing":4}]`},
	}
}
