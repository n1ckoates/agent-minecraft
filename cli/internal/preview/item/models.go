package item

import (
	"fmt"
	"io"
	"math"
	"os"
	"slices"
	"strconv"
	"strings"

	"github.com/n1ckoates/agent-minecraft/cli/internal/preview/assets"
)

// Log receives each reason a preview fell back to an approximation, once per render or bake.
var Log io.Writer = os.Stderr

// Context is the state an item definition may ask about. Everything else reads as an idle, plain
// stack.
type Context struct {
	Display  string
	Cooldown float64
	Flag     bool
}

// Quad is one face. Corners run anticlockwise seen from outside; UVs are fractions of the texture.
// The normal is in model space and is separate from the corners because the game snaps it to an
// axis.
type Quad struct {
	P        [4]vec3
	UV       [4][2]float64
	Normal   vec3
	Texture  *Texture
	Tint     int
	Emission int
	Culled   bool
}

// Layer is a model ready to pose: Display then Local apply to its 0..1 block space.
type Layer struct {
	Model   string
	Quads   []Quad
	Display object
	SideLit bool
	Local   mat
	Skull   bool
}

var (
	conditions = set("custom_model_data", "using_item", "broken", "damaged", "fishing_rod/cast",
		"has_component", "bundle/has_selected_item", "selected", "carried", "extended_view",
		"keybind_down", "view_entity", "component")
	ranges = set("custom_model_data", "bundle/fullness", "damage", "cooldown", "time", "compass",
		"crossbow/pull", "use_cycle", "use_duration", "count")
	// Select properties this preview can answer, and the idle value of each; nil matches no case.
	selects = map[string]*string{
		"custom_model_data": nil, "trim_material": nil, "block_state": nil, "local_time": nil,
		"context_entity_type": nil, "component": nil,
		"main_hand": ptr("right"), "charge_type": ptr("none"), "context_dimension": ptr("minecraft:overworld"),
	}
)

func set(names ...string) map[string]bool {
	m := map[string]bool{}
	for _, n := range names {
		m[n] = true
	}
	return m
}

func ptr(s string) *string { return &s }

var faceNames = [6]string{"down", "up", "north", "south", "west", "east"}

var axes = [6]vec3{{0, -1, 0}, {0, 1, 0}, {0, 0, -1}, {0, 0, 1}, {-1, 0, 0}, {1, 0, 0}}

// Top-left, bottom-left, bottom-right, top-right of each face, seen from outside.
var corners = [6][4][3]int{
	{{0, 0, 1}, {0, 0, 0}, {1, 0, 0}, {1, 0, 1}},
	{{0, 1, 0}, {0, 1, 1}, {1, 1, 1}, {1, 1, 0}},
	{{1, 1, 0}, {1, 0, 0}, {0, 0, 0}, {0, 1, 0}},
	{{0, 1, 1}, {0, 0, 1}, {1, 0, 1}, {1, 1, 1}},
	{{0, 1, 0}, {0, 0, 0}, {0, 0, 1}, {0, 1, 1}},
	{{1, 1, 1}, {1, 0, 1}, {1, 0, 0}, {1, 1, 0}},
}

// models resolves 26.4 item definitions and models into textured quads. It knows nothing about
// cameras or pixels.
type models struct {
	assets   *assets.Assets
	textures map[string]*Texture
	warnings []string
}

func newModels(a *assets.Assets) *models {
	return &models{assets: a, textures: map[string]*Texture{}}
}

func (m *models) json(kind, name string) object {
	o, err := m.assets.JSON(kind, name)
	must(err)
	return o
}

func qualify(value string) string {
	q, err := assets.ID(value)
	if err != nil {
		panic(failure{&kindError{ErrInvalid, err.Error()}})
	}
	return q
}

// oversized reports whether the item asks to spill out of its inventory slot.
func (m *models) oversized(id string) bool {
	item := m.json("items", id)
	return item != nil && flag(item, "oversized_in_gui")
}

func (m *models) item(id string, c Context) []Layer {
	item := m.json("items", id)
	if item == nil {
		hint := ""
		for _, raw := range []string{id, inFolder(id, "item/"), inFolder(id, "block/")} {
			if m.json("models", raw) != nil {
				hint = "; model '" + raw + "' exists, so render that as a raw model"
				break
			}
		}
		throw(ErrNotFound, "No item definition 'items/%s'%s", id, hint)
	}
	if !has(item, "model") {
		throw(nil, "Item definition '%s' has no model", id)
	}
	var out []Layer
	m.resolve(child(item, "model"), c, identity(), &out)
	return out
}

func (m *models) raw(id string) Layer {
	return m.model(id, nil, identity())
}

func inFolder(id, folder string) string {
	colon := strings.Index(id, ":") + 1
	return id[:colon] + folder + id[colon:]
}

func (m *models) resolve(node object, c Context, parent mat, out *[]Layer) {
	local := parent
	if has(node, "transformation") {
		local = multiply(parent, transformation(node["transformation"]))
	}
	switch typ := bare(str(node, "type")); typ {
	case "empty":
	case "model":
		var tints []int
		for _, t := range array(node, "tints") {
			tints = append(tints, m.tint(asObject(t, "tints")))
		}
		*out = append(*out, m.model(str(node, "model"), tints, local))
	case "composite":
		for _, e := range array(node, "models") {
			m.resolve(asObject(e, "models"), c, local, out)
		}
	case "condition":
		property := known(node, conditions)
		on := property == "custom_model_data" && number(node, "index", 0) == 0 && c.Flag
		branch := "on_false"
		if on {
			branch = "on_true"
		}
		m.resolve(child(node, branch), c, local, out)
	case "range_dispatch":
		m.rangeDispatch(node, c, local, out)
	case "select":
		m.selectCase(node, c, local, out)
	case "special":
		*out = append(*out, m.special(node, local))
	case "bundle/selected_item": // An idle bundle shows no selection.
	default:
		throw(ErrUnsupported, "Unsupported item model type '%s'", typ)
	}
}

func (m *models) rangeDispatch(node object, c Context, local mat, out *[]Layer) {
	property := known(node, ranges)
	value := 0.0
	switch property {
	case "cooldown":
		value = c.Cooldown
	case "count":
		value = 1
		if !has(node, "normalize") || flag(node, "normalize") {
			value = 1 / 64.0
		}
	}
	value *= number(node, "scale", 1)
	var chosen object
	best := math.Inf(-1)
	for _, e := range array(node, "entries") {
		entry := asObject(e, "entries")
		threshold := number(entry, "threshold", 0)
		// The client compares floats; matching that keeps exact thresholds on the right side.
		if float32(threshold) <= float32(value) && threshold >= best {
			best = threshold
			chosen = child(entry, "model")
		}
	}
	if chosen == nil {
		chosen = child(node, "fallback")
	}
	if chosen == nil {
		throw(nil, "No '%s' entry for %s and no fallback", property, javaDouble(value))
	}
	m.resolve(chosen, c, local, out)
}

func (m *models) selectCase(node object, c Context, local mat, out *[]Layer) {
	property := bare(str(node, "property"))
	var value *string
	if property == "display_context" {
		value = &c.Display
	} else if v, ok := selects[property]; ok {
		value = v
	} else {
		throw(ErrUnsupported, "Unsupported select property '%s'", property)
	}
	for _, e := range array(node, "cases") {
		option := asObject(e, "cases")
		when := option["when"]
		list, ok := when.([]any)
		if !ok {
			list = []any{when}
		}
		for _, w := range list {
			switch w.(type) {
			case nil, object, []any:
				continue
			}
			if value != nil && bare(asString(w, "when")) == bare(*value) {
				m.resolve(child(option, "model"), c, local, out)
				return
			}
		}
	}
	if !has(node, "fallback") {
		shown := "null"
		if value != nil {
			shown = *value
		}
		throw(nil, "No case for %s=%s and no fallback", property, shown)
	}
	m.resolve(child(node, "fallback"), c, local, out)
}

func known(node object, names map[string]bool) string {
	property := bare(str(node, "property"))
	if !names[property] {
		throw(ErrUnsupported, "Unsupported item property '%s'", property)
	}
	return property
}

func (m *models) tint(node object) int {
	switch typ := bare(str(node, "type")); typ {
	case "constant":
		return tintColor(node["value"])
	case "dye", "firework", "potion", "map_color", "team", "custom_model_data":
		if has(node, "default") {
			return tintColor(node["default"])
		}
		return 0xffffff
	case "grass":
		t := clamp(number(node, "temperature", .5), 0, 1)
		d := clamp(number(node, "downfall", 1), 0, 1) * t
		grass := m.texture("minecraft:colormap/grass")
		return int(grass.at(javaInt((1-t)*float64(grass.W-1)), javaInt((1-d)*float64(grass.H-1))) & 0xffffff)
	default:
		throw(ErrUnsupported, "Unsupported tint source '%s'", typ)
	}
	return 0
}

func tintColor(value any) int {
	a, ok := value.([]any)
	if !ok {
		return int(int32(int64(asNumber(value, "value")))) & 0xffffff
	}
	v := vector(a, "value", 3)
	rgb := 0
	for i := 0; i < 3; i++ {
		rgb = rgb<<8 | javaRound(clamp(v[i], 0, 1)*255)
	}
	return rgb
}

// ---- models

func (m *models) model(id string, tints []int, local mat) Layer {
	slots, displays := object{}, object{}
	var elements []any
	found, generated := false, false
	light, lit := "", false
	var seen []string
	for at, more := id, true; more; {
		name := bare(at)
		if name == "builtin/generated" {
			generated = true
			if !lit {
				light, lit = "front", true
			}
			break
		}
		if name == "builtin/missing" {
			throw(nil, "Model '%s' is the missing model", id)
		}
		q := qualify(at)
		if slices.Contains(seen, q) {
			throw(nil, "Model parent loop: [%s]", strings.Join(seen, ", "))
		}
		seen = append(seen, q)
		json := m.json("models", at)
		if json == nil {
			ancestor := ""
			if at != id {
				ancestor = ", an ancestor of '" + id + "'"
			}
			throw(ErrNotFound, "No model 'models/%s'%s", at, ancestor)
		}
		inherit(slots, child(json, "textures"))
		inherit(displays, child(json, "display"))
		if !found && json["elements"] != nil {
			elements, found = array(json, "elements"), true
		}
		if !lit && has(json, "gui_light") {
			light, lit = asString(json["gui_light"], "gui_light"), true
		}
		if more = has(json, "parent"); more {
			at = asString(json["parent"], "parent")
		}
	}
	var quads []Quad
	if found {
		for _, e := range elements {
			quads = m.element(quads, asObject(e, "elements"), slots, tints, id)
		}
	} else if generated {
		for i := 0; has(slots, "layer"+strconv.Itoa(i)); i++ {
			tint := 0xffffff
			if i < len(tints) {
				tint = tints[i]
			}
			quads = sprite(quads, m.slot(slots, "#layer"+strconv.Itoa(i), id), i, tint)
		}
	}
	return Layer{Model: id, Quads: quads, Display: displays, SideLit: light != "front", Local: local}
}

func inherit(child, parent object) {
	for k, v := range parent {
		if !has(child, k) {
			child[k] = v
		}
	}
}

func (m *models) element(out []Quad, e object, slots object, tints []int, model string) []Quad {
	from, to := vector(e["from"], "from", 3), vector(e["to"], "to", 3)
	box := [2][]float64{from, to}
	spin := identity()
	if has(e, "rotation") {
		r := child(e, "rotation")
		x, y, z := number(r, "x", 0), number(r, "y", 0), number(r, "z", 0)
		if has(r, "axis") {
			switch asString(r["axis"], "axis") {
			case "x":
				x = number(r, "angle", 0)
			case "y":
				y = number(r, "angle", 0)
			default:
				z = number(r, "angle", 0)
			}
		}
		turn := multiply(multiply(rotate(0, 0, z), rotate(0, y, 0)), rotate(x, 0, 0))
		if flag(r, "rescale") {
			var s [3]float64
			for i := 0; i < 3; i++ {
				s[i] = 1 / max(abs(turn[i]), max(abs(turn[4+i]), abs(turn[8+i])))
			}
			turn = multiply(turn, scale(s[0], s[1], s[2]))
		}
		o := vector(r["origin"], "origin", 3)
		spin = multiply(translate(o[0]/16, o[1]/16, o[2]/16), multiply(turn, translate(-o[0]/16, -o[1]/16, -o[2]/16)))
	}
	override := -1
	if has(e, "shade_direction_override") {
		override = slices.Index(faceNames[:], asString(e["shade_direction_override"], "shade_direction_override"))
	}
	faces := child(e, "faces")
	for f := 0; f < 6; f++ {
		if !has(faces, faceNames[f]) {
			continue
		}
		face := child(faces, faceNames[f])
		var uv []float64
		if has(face, "uv") {
			uv = vector(face["uv"], "uv", 4)
		} else {
			uv = defaultUV(f, box[0], box[1])
		}
		turns := javaInt(number(face, "rotation", 0)) / 90 & 3
		index := javaInt(number(face, "tintindex", -1))
		var q Quad
		for i := 0; i < 4; i++ {
			c := corners[f][i]
			q.P[i] = apply(spin, box[c[0]][0]/16, box[c[1]][1]/16, box[c[2]][2]/16)
			k := (i + turns) & 3
			u, v := 2, 3
			if k < 2 {
				u = 0
			}
			if k == 0 || k == 3 {
				v = 1
			}
			q.UV[i] = [2]float64{uv[u] / 16, uv[v] / 16}
		}
		if override >= 0 {
			q.Normal = axes[override]
		} else {
			q.Normal = snap(&q.P)
		}
		q.Texture = m.slot(slots, "#"+strings.TrimPrefix(str(face, "texture"), "#"), model)
		q.Tint = 0xffffff
		if index >= 0 && index < len(tints) {
			q.Tint = tints[index]
		}
		q.Emission = javaInt(number(e, "light_emission", 0))
		q.Culled = true
		out = append(out, q)
	}
	return out
}

func abs(v float64) float64 {
	if v < 0 {
		return -v
	}
	return v
}

func defaultUV(face int, a, b []float64) []float64 {
	switch face {
	case 0:
		return []float64{a[0], 16 - b[2], b[0], 16 - a[2]}
	case 1:
		return []float64{a[0], a[2], b[0], b[2]}
	case 2:
		return []float64{16 - b[0], 16 - b[1], 16 - a[0], 16 - a[1]}
	case 3:
		return []float64{a[0], 16 - b[1], b[0], 16 - a[1]}
	case 4:
		return []float64{a[2], 16 - b[1], b[2], 16 - a[1]}
	}
	return []float64{16 - b[2], 16 - b[1], 16 - a[2], 16 - a[1]}
}

// snap lights a face by whichever axis its geometric normal is nearest, as the game does.
func snap(p *[4]vec3) vec3 {
	n := cross(p)
	best, most := axes[1], 0.0
	for _, axis := range axes {
		if d := dot(n, axis); d > most+1e-9 {
			most, best = d, axis
		}
	}
	return best
}

// sprite is ItemModelGenerator: a front, a back, and an edge wherever an opaque pixel meets a clear
// one.
func sprite(out []Quad, t *Texture, layer, tint int) []Quad {
	lo, hi := (7.5-float64(float64(layer)*.001))/16, (8.5+float64(float64(layer)*.001))/16
	// The client draws the whole square; trimming it to the art lets small sprites fill a turntable.
	x0, y0, x1, y1 := t.W, t.H, 0, 0
	for i, c := range t.ARGB {
		if c>>24 == 0 {
			continue
		}
		x0, x1 = min(x0, i%t.W), max(x1, i%t.W+1)
		y0, y1 = min(y0, i/t.W), max(y1, i/t.W+1)
	}
	if x0 >= x1 {
		return out
	}
	out = flat(out, t, 3, x0, y0, x1, y1, lo, hi, tint)
	out = flat(out, t, 2, x0, y0, x1, y1, lo, hi, tint)
	for y := 0; y < t.H; y++ {
		for x := 0; x < t.W; x++ {
			if t.clear(x, y) {
				continue
			}
			if t.clear(x, y-1) {
				out = flat(out, t, 1, x, y, x+1, y+1, lo, hi, tint)
			}
			if t.clear(x, y+1) {
				out = flat(out, t, 0, x, y, x+1, y+1, lo, hi, tint)
			}
			if t.clear(x-1, y) {
				out = flat(out, t, 4, x, y, x+1, y+1, lo, hi, tint)
			}
			if t.clear(x+1, y) {
				out = flat(out, t, 5, x, y, x+1, y+1, lo, hi, tint)
			}
		}
	}
	return out
}

func flat(out []Quad, t *Texture, face, x0, y0, x1, y1 int, lo, hi float64, tint int) []Quad {
	w, h := float64(t.W), float64(t.H)
	box := [2]vec3{{float64(x0) / w, 1 - float64(y1)/h, lo}, {float64(x1) / w, 1 - float64(y0)/h, hi}}
	q := Quad{Normal: axes[face], Texture: t, Tint: tint, Culled: true}
	for i := 0; i < 4; i++ {
		c := corners[face][i]
		q.P[i] = vec3{box[c[0]][0], box[c[1]][1], box[c[2]][2]}
		// An edge is one texel of colour; sampling its middle avoids the clear neighbour.
		if face == 2 || face == 3 {
			q.UV[i] = [2]float64{q.P[i][0], 1 - q.P[i][1]}
		} else {
			q.UV[i] = [2]float64{(float64(x0) + .5) / w, (float64(y0) + .5) / h}
		}
	}
	return append(out, q)
}

// ---- block-entity style models, which live in client code rather than in JSON

func (m *models) special(node object, local mat) Layer {
	base := m.model(str(node, "base"), nil, local)
	spec := child(node, "model")
	typ := bare(str(spec, "type"))
	var q []Quad
	skull := false
	switch typ {
	case "chest":
		t := m.texture(inFolder(str(spec, "texture"), "entity/chest/"))
		if lid := -90 * degrees * number(spec, "openness", 0); lid != 0 {
			throw(ErrUnsupported, "Open chest item models are unsupported")
		}
		q = box(q, t, 64, 64, 0, 19, 1, 0, 1, 14, 10, 14, 0, false)
		q = box(q, t, 64, 64, 0, 0, 1, 9, 1, 14, 5, 14, 0, false)
		q = box(q, t, 64, 64, 0, 0, 7, 7, 15, 2, 4, 1, 0, false)
	case "shulker_box":
		t := m.texture(inFolder(str(spec, "texture"), "entity/shulker/"))
		if number(spec, "openness", 0) != 0 {
			throw(ErrUnsupported, "Open shulker item models are unsupported")
		}
		q = box(q, t, 64, 64, 0, 0, -8, 8, -8, 16, 12, 16, 0, false)
		q = box(q, t, 64, 64, 0, 28, -8, 16, -8, 16, 8, 16, 0, false)
	case "shield":
		t := m.texture("minecraft:entity/shield/shield_base_nopattern")
		q = box(q, t, 64, 64, 0, 0, -6, -11, -2, 12, 22, 1, 0, false)
		q = box(q, t, 64, 64, 26, 0, -1, -3, -1, 2, 6, 6, 0, false)
	case "trident":
		t := m.texture("minecraft:entity/trident/trident")
		q = box(q, t, 32, 32, 0, 6, -.5, 2, -.5, 1, 25, 1, 0, false)
		q = box(q, t, 32, 32, 4, 0, -1.5, 0, -.5, 3, 2, 1, 0, false)
		q = box(q, t, 32, 32, 4, 3, -2.5, -3, -.5, 1, 4, 1, 0, false)
		q = box(q, t, 32, 32, 0, 0, -.5, -4, -.5, 1, 4, 1, 0, false)
		q = box(q, t, 32, 32, 4, 3, 1.5, -3, -.5, 1, 4, 1, 0, true)
	case "head", "player_head":
		kind := "player"
		if typ != "player_head" {
			kind = bare(str(spec, "kind"))
		}
		var texture string
		switch kind {
		case "player":
			texture = "entity/player/wide/steve"
		case "skeleton":
			texture = "entity/skeleton/skeleton"
		case "wither_skeleton":
			texture = "entity/skeleton/wither_skeleton"
		case "zombie":
			texture = "entity/zombie/zombie"
		case "creeper":
			texture = "entity/creeper/creeper"
		default:
			throw(ErrUnsupported, "Unsupported head kind '%s'", kind)
		}
		if has(spec, "texture") {
			texture = inFolder(str(spec, "texture"), "entity/")
		}
		humanoid := kind == "player" || kind == "zombie"
		t := m.texture(texture)
		th := 32
		if humanoid {
			th = 64
		}
		q = box(q, t, 64, th, 0, 0, -4, -8, -4, 8, 8, 8, 0, false)
		if humanoid {
			q = box(q, t, 64, 64, 32, 0, -4, -8, -4, 8, 8, 8, .25, false)
		}
		skull = true
	default:
		throw(ErrUnsupported, "Special item model '%s' is drawn by client code and is unsupported (supported: chest,"+
			" shulker_box, shield, trident, head, player_head)", typ)
	}
	return Layer{Model: base.Model + " + " + typ, Quads: q, Display: base.Display, SideLit: base.SideLit, Local: local, Skull: skull}
}

// box is one ModelPart cube, in sixteenths, with the standard entity texture unwrap. grow inflates
// the geometry but not the texture, and marks an overlay that is visible from behind.
func box(out []Quad, t *Texture, tw, th int, u, v, x, y, z, w, h, d, grow float64, mirror bool) []Quad {
	x0, x1 := (x-grow)/16, (x+w+grow)/16
	y0, y1 := (y-grow)/16, (y+h+grow)/16
	z0, z1 := (z-grow)/16, (z+d+grow)/16
	if mirror {
		x0, x1 = x1, x0
	}
	a, b, c, e := vec3{x0, y0, z0}, vec3{x1, y0, z0}, vec3{x1, y1, z0}, vec3{x0, y1, z0}
	f, g, i, j := vec3{x0, y0, z1}, vec3{x1, y0, z1}, vec3{x1, y1, z1}, vec3{x0, y1, z1}
	faces := [6][4]vec3{{g, f, a, b}, {c, e, j, i}, {a, f, j, e}, {b, a, e, c}, {g, b, c, i}, {f, g, i, j}}
	uv := [6][4]float64{
		{u + d, v, u + d + w, v + d},
		{u + d + w, v + d, u + d + w + w, v},
		{u, v + d, u + d, v + d + h},
		{u + d, v + d, u + d + w, v + d + h},
		{u + d + w, v + d, u + d + w + d, v + d + h},
		{u + d + w + d, v + d, u + d + w + d + w, v + d + h},
	}
	for k := 0; k < 6; k++ {
		p := faces[k]
		l, m, r, n := uv[k][0]/float64(tw), uv[k][1]/float64(th), uv[k][2]/float64(tw), uv[k][3]/float64(th)
		st := [4][2]float64{{r, m}, {l, m}, {l, n}, {r, n}}
		if mirror {
			p = [4]vec3{p[3], p[2], p[1], p[0]}
			st = [4][2]float64{st[3], st[2], st[1], st[0]}
		}
		out = append(out, Quad{P: p, UV: st, Normal: snap(&p), Texture: t, Tint: 0xffffff, Culled: grow == 0})
	}
	return out
}

// ---- textures

func (m *models) slot(slots object, reference, model string) *Texture {
	at := reference
	for i := 0; strings.HasPrefix(at, "#"); i++ {
		next, ok := slots[at[1:]]
		if !ok || next == nil || i > 32 {
			why := "has an alias cycle through " + reference
			if !ok || next == nil {
				why = "has no texture for " + at
			}
			via := ""
			if at != reference {
				via = " (via " + reference + ")"
			}
			m.warn("model '" + model + "' " + why + via + "; drawing the missing-texture checkerboard")
			return missing()
		}
		if o, isObject := next.(object); isObject {
			at = str(o, "sprite")
		} else {
			at = asString(next, at)
		}
	}
	return m.texture(at)
}

func (m *models) warn(message string) {
	if slices.Contains(m.warnings, message) {
		return
	}
	m.warnings = append(m.warnings, message)
	if Log != nil {
		fmt.Fprintln(Log, "preview: warning: "+message)
	}
}

func (m *models) texture(id string) *Texture {
	cached := m.textures[id]
	if cached == nil {
		cached = m.load(id)
		m.textures[id] = cached
	}
	return cached
}
