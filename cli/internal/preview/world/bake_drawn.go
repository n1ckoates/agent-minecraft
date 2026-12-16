package world

import (
	"strings"
)

// Blocks the client draws in code, rebuilt from their entity textures, plus
// fluids, tints and light emission. Block states carry no biome, patterns,
// profiles or sherds, so those are approximated and reported.

var (
	bakeYaw  = map[string]int{"south": 0, "west": 90, "north": 180, "east": 270}
	bakeDyes = map[string]int{
		"white": 0xF9FFFE, "orange": 0xF9801D, "magenta": 0xC74EBD, "light_blue": 0x3AB3DA,
		"yellow": 0xFED83D, "lime": 0x80C71F, "pink": 0xF38BAA, "gray": 0x474F52,
		"light_gray": 0x9D9D97, "cyan": 0x169C9C, "purple": 0x8932B8, "blue": 0x3C44AA,
		"brown": 0x835432, "green": 0x5E7C16, "red": 0xB02E26, "black": 0x1D1D21,
	}
	bakeSkulls = map[string]string{
		"skeleton": "skeleton/skeleton", "wither_skeleton": "skeleton/wither_skeleton", "zombie": "zombie/zombie",
		"creeper": "creeper/creeper", "player": "player/wide/steve", "piglin": "piglin/piglin",
	}
	bakeTints = map[string]int{
		"spruce_leaves": 0x619961, "birch_leaves": 0x80A755, "lily_pad": 0x208030, "water_cauldron": 0x3F76E4,
		"attached_melon_stem": 0xE0C71C, "attached_pumpkin_stem": 0xE0C71C, "leaf_litter": 0xA17448,
	}
	bakeEmitters = map[string]int{
		"glowstone": 15, "shroomlight": 15, "jack_o_lantern": 15, "fire": 15,
		"lava": 15, "lava_cauldron": 15, "beacon": 15, "conduit": 15,
		"end_portal": 15, "end_gateway": 15, "end_rod": 14, "nether_portal": 11,
		"crying_obsidian": 10, "ender_chest": 7, "enchanting_table": 7, "glow_lichen": 7,
		"sculk_catalyst": 6, "vault": 6, "trial_spawner": 4, "amethyst_cluster": 5,
		"large_amethyst_bud": 4, "medium_amethyst_bud": 2, "small_amethyst_bud": 1,
		"magma_block": 3, "firefly_bush": 2, "brewing_stand": 1, "brown_mushroom": 1,
		"dragon_egg": 1, "end_portal_frame": 1, "sculk_sensor": 1,
		"calibrated_sculk_sensor": 1,
	}
)

// Corners of each cuboid face, and the direction each faces.
var (
	bakeBox        = [6][4]int{{5, 4, 0, 1}, {2, 3, 7, 6}, {0, 4, 7, 3}, {1, 0, 3, 2}, {5, 1, 2, 6}, {4, 5, 6, 7}}
	bakeBoxNormals = [6]int{0, 1, 4, 2, 5, 3}
)

// cuboid appends one box of a code-drawn model, unfolded on its texture the
// way the client's ModelPart does it.
func (b *baker) cuboid(out []bakeFace, tex string, tw, th, u, v float64, low, dims bakeVec,
	place func(bakeVec) bakeVec, tint bakeVec, grow float64) []bakeFace {
	w, h, d := dims[0], dims[1], dims[2]
	x0, y0, z0 := low[0]-grow, low[1]-grow, low[2]-grow
	x1, y1, z1 := low[0]+w+grow, low[1]+h+grow, low[2]+d+grow
	c := [8]bakeVec{{x0, y0, z0}, {x1, y0, z0}, {x1, y1, z0}, {x0, y1, z0}, {x0, y0, z1}, {x1, y0, z1}, {x1, y1, z1}, {x0, y1, z1}}
	spans := [6][4]float64{ // left, top, right, bottom on the texture
		{u + d, v, u + d + w, v + d}, {u + d + w, v + d, u + d + w + w, v}, {u, v + d, u + d, v + d + h},
		{u + d, v + d, u + d + w, v + d + h}, {u + d + w, v + d, u + d + w + d, v + d + h},
		{u + d + w + d, v + d, u + d + w + d + w, v + d + h},
	}
	zero := place(bakeVec{})
	for i := range 6 {
		k := bakeBox[i] // top right, top left, bottom left, bottom right
		pts := [4]bakeVec{place(c[k[1]]), place(c[k[2]]), place(c[k[3]]), place(c[k[0]])}
		l, t, r, bottom := spans[i][0]/tw, spans[i][1]/th, spans[i][2]/tw, spans[i][3]/th
		n := place(bakeNormals[bakeBoxNormals[i]])
		out = bakeAddQuad(out, pts, [4][2]float64{{l, t}, {l, bottom}, {r, bottom}, {r, t}}, b.texture(tex, false),
			bakeVec{n[0] - zero[0], n[1] - zero[1], n[2] - zero[2]}, tint, -1, bakeAutoShade, 0, -1, 0)
	}
	return out
}

func bakeRotationDegrees(props map[string]string) float64 {
	return float64(bakeInteger(props, "rotation", 0)) * 22.5
}

func bakeFacing(props map[string]string) int {
	return bakeYaw[props["facing"]]
}

// drawnInCode returns the faces of a block the client draws in code, and
// false for any other block.
func (b *baker) drawnInCode(name string, props map[string]string) ([]bakeFace, bool) {
	if strings.Contains(name, ":") {
		return nil, false // another namespace's chest need not look like the vanilla one
	}
	switch {
	case strings.HasSuffix(name, "chest"):
		return b.chest(name, props), true
	case strings.HasSuffix(name, "banner"):
		return b.banner(name, props)
	case strings.HasSuffix(name, "_skull") || strings.HasSuffix(name, "_head"):
		return b.skull(name, props)
	case strings.HasSuffix(name, "shulker_box"):
		colour := ""
		if name != "shulker_box" {
			colour = "_" + strings.ReplaceAll(name, "_shulker_box", "")
		}
		if facing, ok := props["facing"]; ok && facing != "up" {
			b.approximate["sideways and upside-down shulker boxes are drawn upright"] = true
		}
		place := func(p bakeVec) bakeVec { return bakeVec{p[0] + 8, 24 - p[1], 8 - p[2]} }
		tex := "entity/shulker/shulker" + colour
		var out []bakeFace
		out = b.cuboid(out, tex, 64, 64, 0, 0, bakeVec{-8, 8, -8}, bakeVec{16, 12, 16}, place, bakeWhite, 0)
		out = b.cuboid(out, tex, 64, 64, 0, 28, bakeVec{-8, 16, -8}, bakeVec{16, 8, 16}, place, bakeWhite, 0)
		return out, true
	case name == "decorated_pot":
		return b.pot(), true
	}
	return nil, false
}

func (b *baker) chest(name string, props map[string]string) []bakeFace {
	kind := strings.ReplaceAll(strings.ReplaceAll(name, "waxed_", ""), "_chest", "")
	if strings.HasSuffix(kind, "copper") && kind != "copper" {
		kind = "copper_" + strings.ReplaceAll(kind, "_copper", "")
	}
	half, ok := props["type"]
	if !ok {
		half = "single"
	}
	x, w, lx, lw := 1.0, 14.0, 7.0, 2.0
	switch half {
	case "left":
		x, w, lx, lw = 0, 15, 0, 1
	case "right":
		w, lx, lw = 15, 15, 1
	}
	if kind == "chest" {
		kind = "normal"
	}
	tex := "entity/chest/" + kind
	if half != "single" {
		tex += "_" + half
	}
	turn := bakeRotation('y', float64(0-bakeFacing(props)))
	place := func(p bakeVec) bakeVec { return turn.about(p, bakeCentre) }
	var out []bakeFace
	out = b.cuboid(out, tex, 64, 64, 0, 19, bakeVec{x, 0, 1}, bakeVec{w, 10, 14}, place, bakeWhite, 0)
	out = b.cuboid(out, tex, 64, 64, 0, 0, bakeVec{x, 9, 1}, bakeVec{w, 5, 14}, place, bakeWhite, 0)
	out = b.cuboid(out, tex, 64, 64, 0, 0, bakeVec{lx, 7, 15}, bakeVec{lw, 4, 1}, place, bakeWhite, 0)
	return out
}

func (b *baker) banner(name string, props map[string]string) ([]bakeFace, bool) {
	wall := strings.HasSuffix(name, "wall_banner")
	dye, ok := bakeDyes[strings.ReplaceAll(strings.ReplaceAll(name, "_wall_banner", ""), "_banner", "")]
	if !ok {
		return nil, false
	}
	b.approximate["banners show their base colour only: block states carry no patterns"] = true
	tint := bakeRGB(dye)
	var degrees float64
	if wall {
		degrees = float64(bakeFacing(props))
	} else {
		degrees = bakeRotationDegrees(props)
	}
	turn := bakeRotation('y', 0-degrees)
	s := 2 / 3.0
	place := func(p bakeVec) bakeVec {
		q := turn.apply(bakeVec{p[0] * s, -p[1] * s, -p[2] * s})
		return bakeVec{q[0] + 8, q[1], q[2] + 8}
	}
	wood, cloth := "entity/banner/banner_base", "entity/banner/base"
	var out []bakeFace
	if wall {
		out = b.cuboid(out, wood, 64, 64, 0, 42, bakeVec{-10, -20.5, 9.5}, bakeVec{20, 2, 2}, place, bakeWhite, 0)
		out = b.cuboid(out, cloth, 64, 64, 0, 0, bakeVec{-10, -20.5, 8.5}, bakeVec{20, 40, 1}, place, tint, 0)
	} else {
		out = b.cuboid(out, wood, 64, 64, 44, 0, bakeVec{-1, -42, -1}, bakeVec{2, 42, 2}, place, bakeWhite, 0)
		out = b.cuboid(out, wood, 64, 64, 0, 42, bakeVec{-10, -44, -1}, bakeVec{20, 2, 2}, place, bakeWhite, 0)
		out = b.cuboid(out, cloth, 64, 64, 0, 0, bakeVec{-10, -44, -2}, bakeVec{20, 40, 1}, place, tint, 0)
	}
	return out, true
}

func (b *baker) skull(name string, props map[string]string) ([]bakeFace, bool) {
	kind := strings.ReplaceAll(name, "_wall", "")
	kind = strings.ReplaceAll(kind, "_skull", "")
	kind = strings.ReplaceAll(kind, "_head", "")
	skin, ok := bakeSkulls[kind]
	if !ok {
		return nil, false
	}
	if kind == "player" {
		b.approximate["player heads use the default skin: block states carry no profile"] = true
	}
	wall := strings.Contains(name, "_wall_")
	facing := bakeFacing(props)
	var degrees float64
	if wall {
		degrees = float64(facing + 180)
	} else {
		degrees = bakeRotationDegrees(props)
	}
	turn := bakeRotation('y', 0-degrees)
	stepX, stepZ := 0.0, 0.0
	switch facing {
	case 90:
		stepX = -1
	case 270:
		stepX = 1
	}
	switch facing {
	case 0:
		stepZ = 1
	case 180:
		stepZ = -1
	}
	at := bakeVec{8, 0, 8}
	if wall {
		at = bakeVec{8 - stepX*4, 4, 8 - stepZ*4}
	}
	place := func(p bakeVec) bakeVec {
		q := turn.apply(bakeVec{-p[0], -p[1], p[2]})
		return bakeVec{q[0] + at[0], q[1] + at[1], q[2] + at[2]}
	}
	tex := "entity/" + skin
	th := 64.0
	if strings.Contains(kind, "skeleton") || kind == "creeper" {
		th = 32
	}
	low, dims := bakeVec{-4, -8, -4}, bakeVec{8, 8, 8}
	if kind == "piglin" {
		low, dims = bakeVec{-5, -8, -4}, bakeVec{10, 8, 8}
	}
	var out []bakeFace
	out = b.cuboid(out, tex, 64, th, 0, 0, low, dims, place, bakeWhite, 0)
	if kind == "player" || kind == "zombie" {
		out = b.cuboid(out, tex, 64, th, 32, 0, low, dims, place, bakeWhite, 0.25)
	}
	return out, true
}

func (b *baker) pot() []bakeFace {
	b.approximate["decorated pots are drawn plain: block states carry no sherds"] = true
	base, side := "entity/decorated_pot/decorated_pot_base", "entity/decorated_pot/decorated_pot_side"
	lo, hi := bakeVec{1, 0, 1}, bakeVec{15, 16, 15}
	var out []bakeFace
	l, r := 1/16.0, 15/16.0
	for d := 2; d < 6; d++ {
		out = bakeAddQuad(out, bakeCorners(d, lo, hi), [4][2]float64{{l, 0}, {l, 1}, {r, 1}, {r, 0}},
			b.texture(side, false), bakeNormals[d], bakeWhite, -1, bakeAutoShade, 0, -1, 0)
	}
	top := [4][2]float64{{0, 13 / 32.0}, {0, 27 / 32.0}, {14 / 32.0, 27 / 32.0}, {14 / 32.0, 13 / 32.0}}
	for d := range 2 {
		out = bakeAddQuad(out, bakeCorners(d, lo, hi), top, b.texture(base, false), bakeNormals[d], bakeWhite,
			-1, bakeAutoShade, 0, -1, 0)
	}
	same := func(p bakeVec) bakeVec { return p }
	out = b.cuboid(out, base, 32, 32, 0, 0, bakeVec{4, 17, 4}, bakeVec{8, 3, 8}, same, bakeWhite, 0)
	out = b.cuboid(out, base, 32, 32, 0, 5, bakeVec{5, 16, 5}, bakeVec{6, 1, 6}, same, bakeWhite, 0)
	return out
}

// fluid returns two models: an open surface, and the full column used when
// the same fluid is above.
func (b *baker) fluid(kind, level int) [2]int {
	key := bakeFluidKey{kind, level}
	if known, ok := b.fluids[key]; ok {
		return known
	}
	name, tint := "lava", bakeWhite
	if kind == bakeWater {
		name, tint = "water", bakeRGB(0x3F76E4)
	}
	heights := [2]float64{16, 16}
	if level < 8 {
		heights[0] = 16.0 * float64(8-level) / 9
	}
	var made [2]int
	for i := range 2 {
		var out []bakeFace
		still, flow := b.texture("block/"+name+"_still", false), b.texture("block/"+name+"_flow", false)
		v := heights[i] / 32
		for d := range 6 {
			pts := bakeCorners(d, bakeVec{}, bakeVec{16, heights[i], 16})
			uv, tex := [4][2]float64{{0, 0}, {0, v}, {.5, v}, {.5, 0}}, flow
			if d < 2 {
				uv, tex = bakeWhole, still
			}
			out = bakeAddQuad(out, pts, uv, tex, bakeNormals[d], tint, d, bakeAutoShade, 0, 1, kind)
			if d == 1 { // the surface is visible from below too
				out = bakeAddQuad(out, pts, uv, still, bakeNormals[0], tint, d, bakeAutoShade, 0, 1, kind)
			}
		}
		made[i] = b.add(out)
	}
	b.fluids[key] = made
	return made
}

func bakeRGB(value int) bakeVec {
	return bakeVec{float64(value>>16&255) / 255.0, float64(value>>8&255) / 255.0, float64(value&255) / 255.0}
}

// tint uses plains colours: block states carry no biome.
func (b *baker) tint(name string, props map[string]string, index int) bakeVec {
	switch name {
	case "redstone_wire":
		f := float64(bakeInteger(props, "power", 0)) / 15.0
		lit := 0.3
		if f != 0 {
			lit = 0.4
		}
		return bakeVec{float64(f*0.6) + lit, max(0, float64(float64(f*f)*0.7)-0.5), max(0, float64(float64(f*f)*0.6)-0.7)}
	case "melon_stem", "pumpkin_stem":
		age := bakeInteger(props, "age", 7)
		return bakeVec{float64(age*32) / 255.0, float64(255-age*8) / 255.0, float64(age*4) / 255.0}
	}
	if fixed, ok := bakeTints[name]; ok {
		return bakeRGB(fixed)
	}
	if index == 0 && (name == "pink_petals" || name == "wildflowers") {
		return bakeWhite
	}
	b.approximate["grass and foliage use plains colours: block states carry no biome"] = true
	if strings.HasSuffix(name, "leaves") || name == "vine" {
		return bakeRGB(0x77AB2F)
	}
	return bakeRGB(0x91BD59)
}

func bakeEmission(name string, props map[string]string) int {
	lit := props["lit"] == "true"
	litLevel := func(level int) int {
		if lit {
			return level
		}
		return 0
	}
	switch {
	case name == "light":
		return bakeInteger(props, "level", 15)
	case strings.HasSuffix(name, "candle") || strings.HasSuffix(name, "candle_cake"):
		if !lit {
			return 0
		}
		return 3 * bakeInteger(props, "candles", 1)
	case strings.HasSuffix(name, "copper_bulb"):
		worn := 15
		switch {
		case strings.Contains(name, "exposed"):
			worn = 12
		case strings.Contains(name, "weathered"):
			worn = 8
		case strings.Contains(name, "oxidized"):
			worn = 4
		}
		return litLevel(worn)
	case strings.HasPrefix(name, "soul_") && (strings.HasSuffix(name, "torch") || strings.HasSuffix(name, "lantern") ||
		strings.HasSuffix(name, "fire")):
		if strings.HasSuffix(name, "campfire") && !lit {
			return 0
		}
		return 10
	case strings.Contains(name, "redstone") && strings.HasSuffix(name, "torch"):
		if props["lit"] == "false" {
			return 0
		}
		return 7
	case strings.HasSuffix(name, "torch"):
		return 14
	case strings.HasSuffix(name, "campfire"), name == "redstone_lamp":
		return litLevel(15)
	case name == "furnace" || name == "smoker" || name == "blast_furnace":
		return litLevel(13)
	case strings.HasSuffix(name, "redstone_ore"):
		return litLevel(9)
	case strings.HasPrefix(name, "cave_vines"):
		if props["berries"] == "true" {
			return 14
		}
		return 0
	case name == "sea_pickle":
		if props["waterlogged"] == "true" {
			return 3 + 3*bakeInteger(props, "pickles", 1)
		}
		return 0
	case name == "respawn_anchor":
		return [5]int{0, 3, 7, 11, 15}[min(max(bakeInteger(props, "charges", 0), 0), 4)]
	case strings.HasSuffix(name, "froglight") || strings.HasSuffix(name, "lantern"):
		return 15
	}
	return bakeEmitters[name]
}
