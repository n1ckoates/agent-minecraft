package item

import (
	"fmt"
	"math"
	"sort"
	"strings"

	"github.com/n1ckoates/agent-minecraft/cli/internal/preview/assets"
	"github.com/n1ckoates/agent-minecraft/cli/internal/preview/world"
)

// Stack is an item stack as a renderer sees it: the item model definition to use and
// custom_model_data flag 0.
type Stack struct {
	Model string `json:"model"`
	Flag  bool   `json:"flag"`
}

// Entity is a saved entity a still picture can show, as the preview's entity reader serialises
// it. Kind is display, frame or painting; the other fields are those of that kind.
//
// A display has exactly one of BlockState and Item. Its Transformation is 4x4 row-major,
// translation · left rotation · scale · right rotation; Light is block light | sky light << 4 from
// a brightness override, or -1 for the light where it stands; Context is the item_display context,
// such as none or fixed. Facing is the direction a painting's or frame's front looks, as 0..5 down,
// up, north, south, west, east, and Rotation is a framed item's eighths of a turn.
type Entity struct {
	Kind           string    `json:"kind"`
	X              float64   `json:"x"`
	Y              float64   `json:"y"`
	Z              float64   `json:"z"`
	Yaw            float32   `json:"yaw"`
	Pitch          float32   `json:"pitch"`
	Billboard      string    `json:"billboard,omitempty"`
	Transformation []float64 `json:"transformation,omitempty"`
	Light          int       `json:"light"`
	BlockState     string    `json:"blockState,omitempty"`
	Item           *Stack    `json:"item,omitempty"`
	Context        string    `json:"context,omitempty"`
	Variant        string    `json:"variant,omitempty"`
	Facing         int       `json:"facing"`
	Rotation       int       `json:"rotation"`
	Invisible      bool      `json:"invisible,omitempty"`
	Glow           bool      `json:"glow,omitempty"`
}

// FrameState is the block state that draws a visible item frame.
func FrameState(e Entity) string {
	kind := "item_frame"
	if e.Glow {
		kind = "glow_item_frame"
	}
	return fmt.Sprintf("minecraft:%s[map=%t]", kind, e.Item != nil && bare(e.Item.Model) == "filled_map")
}

// BlockStates lists, sorted, the states BakeEntities needs baked: block displays and item frames.
func BlockStates(entities []Entity) []string {
	seen := map[string]bool{}
	var out []string
	for _, e := range entities {
		state := ""
		if e.Kind == "display" && e.BlockState != "" {
			state = e.BlockState
		} else if e.Kind == "frame" && !e.Invisible {
			state = FrameState(e)
		}
		if state != "" && !seen[state] {
			seen[state] = true
			out = append(out, state)
		}
	}
	sort.Strings(out)
	return out
}

var (
	shades  = [6]float64{0.5, 1, 0.8, 0.8, 0.6, 0.6}
	normals = axes
	yRots   = [6]float32{0, 0, 180, 0, 90, 270} // Direction.toYRot by 3D index
)

// baker poses saved entities as extra models for the world renderer. Each entity becomes one
// model anchored at the cell that holds its position, where the client also samples its light.
// Poses follow the 26.4 client's display, item frame and painting renderers; shading is the block
// renderer's per-face approximation rather than the entity shader.
type baker struct {
	assets     *assets.Assets
	blocks     *world.Baked
	items      *models
	view       world.View
	textures   []world.Texture
	models     [][]world.Quad
	textureIDs map[*Texture]int
	notes      map[string]bool
}

// BakeEntities appends one model per drawable entity to a copy of blocks, and returns where to
// put each: its local origin goes at the corner of world cell X, Y, Z. blocks must hold every state
// in BlockStates. Entities that cannot be drawn are skipped with a note on Log.
func BakeEntities(a *assets.Assets, blocks *world.Baked, entities []Entity, view world.View) (*world.Baked, []world.Prop) {
	if len(entities) == 0 {
		return blocks, nil
	}
	b := &baker{
		assets: a, blocks: blocks, items: newModels(a), view: view,
		textures:   append([]world.Texture(nil), blocks.Textures...),
		models:     append([][]world.Quad(nil), blocks.Models...),
		textureIDs: map[*Texture]int{}, notes: map[string]bool{},
	}
	var props []world.Prop
	for _, e := range entities {
		ax, ay, az := javaInt(math.Floor(e.X)), javaInt(math.Floor(e.Y)), javaInt(math.Floor(e.Z))
		at := translate(e.X-float64(ax), e.Y-float64(ay), e.Z-float64(az))
		quads, err := b.entity(e, at)
		if err != nil {
			b.notes[describe(e)+": "+err.Error()] = true
			continue
		}
		if len(quads) == 0 {
			continue
		}
		b.models = append(b.models, quads)
		props = append(props, world.Prop{Model: len(b.models) - 1, X: ax, Y: ay, Z: az})
	}
	notes := make([]string, 0, len(b.notes))
	for n := range b.notes {
		notes = append(notes, n)
	}
	sort.Strings(notes)
	for _, n := range notes {
		if Log != nil {
			fmt.Fprintln(Log, "preview: entity approximate: "+n)
		}
	}
	return &world.Baked{Textures: b.textures, Models: b.models, States: blocks.States}, props
}

func (b *baker) entity(e Entity, at mat) (out []world.Quad, err error) {
	defer catch(&err)
	switch e.Kind {
	case "display":
		b.display(&out, e, at)
	case "frame":
		b.frame(&out, e, at)
	case "painting":
		b.painting(&out, e, at)
	default:
		throw(ErrUnsupported, "unknown entity kind '%s'", e.Kind)
	}
	return out, nil
}

func describe(e Entity) string {
	what := e.Kind
	switch e.Kind {
	case "display":
		if e.BlockState != "" {
			what = "block display " + e.BlockState
		} else if e.Item != nil {
			what = "item display " + e.Item.Model
		}
	case "frame":
		what = "item frame"
	case "painting":
		what = "painting " + e.Variant
	}
	return fmt.Sprintf("%s at %.2f %.2f %.2f", what, e.X, e.Y, e.Z)
}

// ---------------------------------------------------------------- poses

func (b *baker) display(out *[]world.Quad, d Entity, at mat) {
	yaw, pitch := d.Yaw, d.Pitch
	cameraYaw, cameraPitch := float32(b.view.Yaw)-180, float32(-b.view.Pitch)
	switch d.Billboard {
	case "horizontal":
		pitch = cameraPitch
	case "vertical":
		yaw = cameraYaw
	case "center":
		yaw, pitch = cameraYaw, cameraPitch
	}
	if d.Billboard != "fixed" {
		b.notes["billboards face this preview's camera"] = true
	}
	if len(d.Transformation) != 16 {
		throw(ErrInvalid, "display transformation needs 16 numbers, not %d", len(d.Transformation))
	}
	var transformation mat
	copy(transformation[:], d.Transformation)
	pose := multiply(multiply(at, multiply(rotate(0, -float64(yaw), 0), rotate(float64(pitch), 0, 0))), transformation)
	if d.BlockState != "" {
		b.block(out, d.BlockState, pose, d.Light)
		return
	}
	if d.Item == nil {
		throw(ErrInvalid, "display has neither a block state nor an item")
	}
	if strings.HasSuffix(d.Context, "lefthand") {
		b.notes["left-hand item displays use the right-hand pose"] = true
	}
	b.item(out, *d.Item, rightHand(d.Context), multiply(pose, rotate(0, 180, 0)), d.Light)
}

func rightHand(context string) string {
	switch context {
	case "thirdperson_lefthand":
		return "thirdperson_righthand"
	case "firstperson_lefthand":
		return "firstperson_righthand"
	}
	return context
}

func (b *baker) frame(out *[]world.Quad, f Entity, at mat) {
	step := normals[f.Facing]
	flat := f.Facing >= 2
	xRot, yRot := 90.0, 180.0
	if flat {
		xRot, yRot = 0, float64(180-yRots[f.Facing])
	} else if f.Facing == 1 {
		xRot = -90
	}
	pose := multiply(
		multiply(at, translate(step[0]*.46875, step[1]*.46875, step[2]*.46875)),
		multiply(rotate(xRot, 0, 0), rotate(0, yRot, 0)))
	light := -1
	if f.Glow {
		light = 15 | 15<<4
	}
	if !f.Invisible {
		b.block(out, FrameState(f), multiply(pose, translate(-.5, -.5, -.5)), light)
	}
	if f.Item == nil {
		return
	}
	if bare(f.Item.Model) == "filled_map" {
		b.notes["framed maps show an empty map frame: map contents are not saved with the entity"] = true
		return
	}
	depth := .4375
	if f.Invisible {
		depth = .5
	}
	held := multiply(
		multiply(pose, translate(0, 0, depth)),
		multiply(rotate(0, 0, float64(f.Rotation*45)), scale(.5, .5, .5)))
	b.item(out, *f.Item, "fixed", held, light)
}

// painting shows the variant's art across its blocks on the front, and the wood on the back and
// rim. Paintings are 1/16 deep and centred on their position. Sizes follow the art's pixel density
// relative to the 1x1 back.
func (b *baker) painting(out *[]world.Quad, p Entity, at mat) {
	variant := qualify(p.Variant)
	colon := strings.Index(variant, ":")
	id := variant[:colon+1] + "painting/" + variant[colon+1:]
	data, err := b.assets.Read("textures", id, ".png")
	must(err)
	if data == nil {
		b.notes["painting "+variant+" has no texture at textures/"+id[colon+1:]+".png;"+
			" data-driven variants with other asset IDs are not resolved"] = true
	}
	art := b.items.texture(id)
	back := b.items.texture("minecraft:painting/back")
	density := float32(max(1, back.W))
	w := max(1, javaRound(float64(float32(art.W)/density)))
	h := max(1, javaRound(float64(float32(art.H)/density)))
	pose := multiply(at, rotate(0, -float64(yRots[p.Facing]), 0))
	x0, y0, near, rim := -float64(w)/2, -float64(h)/2, 1/32.0, 1/16.0
	quads := []Quad{rect(art, vec3{x0, -y0, near}, vec3{float64(w), 0, 0}, vec3{0, float64(-h), 0}, 3, 0, 0, 1, 1)}
	for i := 0; i < w; i++ {
		for j := 0; j < h; j++ {
			quads = append(quads, rect(back, vec3{x0 + float64(i) + 1, -y0 - float64(j), -near},
				vec3{-1, 0, 0}, vec3{0, -1, 0}, 2, 0, 0, 1, 1))
		}
	}
	for i := 0; i < w; i++ {
		quads = append(quads,
			rect(back, vec3{x0 + float64(i), -y0, -near}, vec3{1, 0, 0}, vec3{0, 0, rim}, 1, 0, 0, 1, rim),
			rect(back, vec3{x0 + float64(i), y0, near}, vec3{1, 0, 0}, vec3{0, 0, -rim}, 0, 0, 0, 1, rim))
	}
	for j := 0; j < h; j++ {
		quads = append(quads,
			rect(back, vec3{x0, -y0 - float64(j), -near}, vec3{0, 0, rim}, vec3{0, -1, 0}, 4, 0, 0, rim, 1),
			rect(back, vec3{-x0, -y0 - float64(j), near}, vec3{0, 0, -rim}, vec3{0, -1, 0}, 5, 0, 0, rim, 1))
	}
	for i := range quads {
		b.itemQuad(out, &quads[i], pose, -1)
	}
}

// rect is a rectangle from a corner and two edges, with UVs u0,v0 at the corner and u1,v1
// opposite.
func rect(t *Texture, p, eu, ev vec3, facing int, u0, v0, u1, v1 float64) Quad {
	b := vec3{p[0] + ev[0], p[1] + ev[1], p[2] + ev[2]}
	c := vec3{b[0] + eu[0], b[1] + eu[1], b[2] + eu[2]}
	d := vec3{p[0] + eu[0], p[1] + eu[1], p[2] + eu[2]}
	return Quad{
		P:      [4]vec3{p, b, c, d},
		UV:     [4][2]float64{{u0, v0}, {u0, v1}, {u1, v1}, {u1, v0}},
		Normal: normals[facing], Texture: t, Tint: 0xffffff, Culled: true,
	}
}

// ---------------------------------------------------------------- geometry

// block poses a baked block state's first choice of each part in a 0..1 cell space.
func (b *baker) block(out *[]world.Quad, state string, pose mat, light int) {
	s, ok := b.blocks.States[state]
	if !ok {
		throw(ErrInvalid, "block state %s was not baked", state)
	}
	normal, ok := normalMatrix(pose)
	if !ok {
		return
	}
	for _, part := range s.Parts {
		if len(part) == 0 {
			continue
		}
		for _, q := range b.blocks.Models[world.Pick(part, 0, 0, 0)] {
			p := apply(pose, float64(q.P.X), float64(q.P.Y), float64(q.P.Z))
			eu, ev := linear(pose, wide(q.EU)), linear(pose, wide(q.EV))
			n, ok := unitOf(linear(normal, wide(q.N)))
			if !ok {
				continue
			}
			facing := nearest(n)
			shade := q.Shade
			if math.Abs(float64(q.Shade)-shades[q.Facing]) < 1e-6 { // directional
				shade = float32(shades[facing])
			}
			*out = append(*out, entityQuad(p, eu, ev, n, q.U, q.V, q.UU, q.UV, q.VU, q.VV, q.Tint, shade, q.Tex, q.Glow, light, facing))
		}
	}
}

func (b *baker) item(out *[]world.Quad, stack Stack, context string, pose mat, light int) {
	for _, l := range b.items.item(qualify(stack.Model), Context{context, 0, stack.Flag}) {
		m := multiply(multiply(pose, display(l.Display, context)), l.Local)
		for i := range l.Quads {
			b.itemQuad(out, &l.Quads[i], m, light)
		}
	}
}

// itemQuad gives overlays that are visible from behind a second, reversed face, because the
// tracer culls back faces.
func (b *baker) itemQuad(out *[]world.Quad, q *Quad, m mat, light int) {
	var c [4]vec3
	for i := 0; i < 4; i++ {
		c[i] = apply(m, q.P[i][0], q.P[i][1], q.P[i][2])
	}
	eu, ev := minus(c[3], c[0]), minus(c[1], c[0])
	normal, ok := normalMatrix(m)
	if !ok {
		return
	}
	lit, ok := unitOf(linear(normal, q.Normal))
	n, ok2 := unitOf(vec3{float64(ev[1]*eu[2]) - float64(ev[2]*eu[1]), float64(ev[2]*eu[0]) - float64(ev[0]*eu[2]), float64(ev[0]*eu[1]) - float64(ev[1]*eu[0])})
	if !ok || !ok2 {
		return
	}
	if dot(n, lit) < 0 {
		n = vec3{-n[0], -n[1], -n[2]}
	}
	uv := q.UV
	tex, facing := b.texture(q.Texture), nearest(lit)
	tint := world.V{X: float32(q.Tint>>16&255) / 255, Y: float32(q.Tint>>8&255) / 255, Z: float32(q.Tint&255) / 255}
	u, v := float32(uv[0][0]), float32(uv[0][1])
	uu, uv1 := float32(uv[3][0]-uv[0][0]), float32(uv[3][1]-uv[0][1])
	vu, vv := float32(uv[1][0]-uv[0][0]), float32(uv[1][1]-uv[0][1])
	*out = append(*out, entityQuad(c[0], eu, ev, n, u, v, uu, uv1, vu, vv, tint, float32(shades[facing]), tex, q.Emission, light, facing))
	if !q.Culled {
		back := vec3{-n[0], -n[1], -n[2]}
		behind := nearest(back)
		*out = append(*out, entityQuad(c[0], eu, ev, back, u, v, uu, uv1, vu, vv, tint, float32(shades[behind]), tex, q.Emission, light, behind))
	}
}

// entityQuad skips smooth lighting: AO -1 takes the light of the anchor cell, raised by an
// element's own emission, and AO -2 holds a brightness override in Glow as block | sky << 4.
func entityQuad(p, eu, ev, n vec3, u, v, uu, uv, vu, vv float32, tint world.V, shade float32, tex, glow, light, facing int) world.Quad {
	ao, lit := -1, glow
	if light >= 0 {
		ao, lit = -2, max(light&15, min(glow, 15))|light&0xF0
	}
	return world.Quad{
		P: narrow(p), EU: narrow(eu), EV: narrow(ev), N: narrow(n),
		U: u, V: v, UU: uu, UV: uv, VU: vu, VV: vv, Tint: tint, Shade: shade,
		Tex: tex, Cull: -1, Glow: lit, AO: ao, Fluid: 0, Facing: facing,
	}
}

func (b *baker) texture(t *Texture) int {
	if known, ok := b.textureIDs[t]; ok {
		return known
	}
	rgba := make([]byte, t.W*t.H*4)
	soft := false
	for i, c := range t.ARGB {
		a := c >> 24
		rgba[i*4], rgba[i*4+1], rgba[i*4+2], rgba[i*4+3] = byte(c>>16), byte(c>>8), byte(c), byte(a)
		soft = soft || a > 25 && a < 230
	}
	b.textures = append(b.textures, world.Texture{W: t.W, H: t.H, Partial: soft, RGBA: rgba})
	b.textureIDs[t] = len(b.textures) - 1
	return len(b.textures) - 1
}

// ---------------------------------------------------------------- arithmetic

// normalMatrix is the inverse transpose of a pose's linear part, which carries normals; false
// when the pose flattens space.
func normalMatrix(m mat) (mat, bool) {
	a, b, c := m[0], m[1], m[2]
	d, e, f := m[4], m[5], m[6]
	g, h, i := m[8], m[9], m[10]
	det := float64(a*(float64(e*i)-float64(f*h))) - float64(b*(float64(d*i)-float64(f*g))) + float64(c*(float64(d*h)-float64(e*g)))
	if math.Abs(det) < 1e-12 {
		return mat{}, false
	}
	// Cofactors divided by the determinant: the inverse transpose, laid out like a pose.
	return mat{
		(float64(e*i) - float64(f*h)) / det, -(float64(d*i) - float64(f*g)) / det, (float64(d*h) - float64(e*g)) / det, 0,
		-(float64(b*i) - float64(c*h)) / det, (float64(a*i) - float64(c*g)) / det, -(float64(a*h) - float64(b*g)) / det, 0,
		(float64(b*f) - float64(c*e)) / det, -(float64(a*f) - float64(c*d)) / det, (float64(a*e) - float64(b*d)) / det, 0,
		0, 0, 0, 1,
	}, true
}

func wide(v world.V) vec3 { return vec3{float64(v.X), float64(v.Y), float64(v.Z)} }

func narrow(v vec3) world.V { return world.V{X: float32(v[0]), Y: float32(v[1]), Z: float32(v[2])} }

func linear(m mat, v vec3) vec3 {
	return vec3{
		float64(m[0]*v[0]) + float64(m[1]*v[1]) + float64(m[2]*v[2]),
		float64(m[4]*v[0]) + float64(m[5]*v[1]) + float64(m[6]*v[2]),
		float64(m[8]*v[0]) + float64(m[9]*v[1]) + float64(m[10]*v[2]),
	}
}

func minus(a, b vec3) vec3 { return vec3{a[0] - b[0], a[1] - b[1], a[2] - b[2]} }

func unitOf(v vec3) (vec3, bool) {
	l := math.Sqrt(dot(v, v))
	if l < 1e-12 {
		return vec3{}, false
	}
	return vec3{v[0] / l, v[1] / l, v[2] / l}, true
}

func nearest(n vec3) int {
	best := 0
	for d := 1; d < 6; d++ {
		if dot(n, normals[d]) > dot(n, normals[best]) {
			best = d
		}
	}
	return best
}
