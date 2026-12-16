package world

import (
	"errors"
	"fmt"
	"io"
	"math"
	"os"
	"slices"
	"sort"
	"strconv"
	"strings"

	"github.com/n1ckoates/agent-minecraft/cli/internal/preview/assets"
)

// Bake turns block states into flat textured quads for the world renderer,
// keyed by the text each state was given as. Approximations are listed on
// standard error.
//
// Geometry comes from blockstate and model JSON. The few blocks the client
// draws in code (chests, banners, skulls, shulker boxes, pots, fluids) are
// rebuilt from the same entity textures. Arithmetic stays in float64 until
// the finished quads are stored.
//
// defaults maps a bare block name to its default state's properties as
// "key=value,key=value", because a palette can omit a default state's
// properties. It may be nil.
func Bake(a *assets.Assets, states []string, defaults map[string]string) (*Baked, error) {
	return BakeTo(os.Stderr, a, states, defaults)
}

// BakeTo is Bake with approximations written to warnings, which may be nil.
func BakeTo(warnings io.Writer, a *assets.Assets, states []string, defaults map[string]string) (*Baked, error) {
	b := &baker{
		assets:      a,
		defaults:    defaults,
		models:      [][]Quad{{}},
		textureIDs:  map[bakeTextureKey]int{},
		fluids:      map[bakeFluidKey][2]int{},
		merged:      map[string]*bakeModel{},
		documents:   map[string]*bakeObject{},
		names:       map[string]int{},
		missing:     map[string]bool{},
		approximate: map[string]bool{},
	}
	out := make(map[string]State, len(states))
	for _, text := range states {
		if _, done := out[text]; done {
			continue
		}
		state, err := b.safeState(text)
		if err != nil {
			return nil, err
		}
		out[text] = state
	}
	if warnings != nil {
		for _, s := range bakeSorted(b.missing) {
			fmt.Fprintln(warnings, "preview: no exact model for "+s)
		}
		for _, s := range bakeSorted(b.approximate) {
			fmt.Fprintln(warnings, "preview: approximate: "+s)
		}
	}
	return &Baked{Textures: b.textures, Models: b.models, States: out}, nil
}

func bakeSorted(set map[string]bool) []string {
	out := make([]string, 0, len(set))
	for s := range set {
		out = append(out, s)
	}
	sort.Strings(out)
	return out
}

type baker struct {
	assets   *assets.Assets
	defaults map[string]string

	textures   []Texture
	solid      []bool // per texture: every texel is opaque
	textureIDs map[bakeTextureKey]int
	models     [][]Quad
	fluids     map[bakeFluidKey][2]int
	merged     map[string]*bakeModel
	documents  map[string]*bakeObject // parsed JSON by kind and ID, nil when missing
	names      map[string]int

	missing, approximate map[string]bool
}

type bakeTextureKey struct {
	name        string
	translucent bool
}

type bakeFluidKey struct{ kind, level int }

// bakeLook is a state's weighted parts and the faces that decide its coverage.
type bakeLook struct {
	parts [][]Choice
	shape []bakeFace
}

const (
	bakeWater = 1
	bakeLava  = 2
)

var (
	bakeAlwaysWet = bakeSet("water", "bubble_column", "kelp", "kelp_plant", "seagrass", "tall_seagrass")
	bakeInvisible = bakeSet("air", "cave_air", "void_air", "barrier", "light", "structure_void", "moving_piston")
	bakeNoModel   = bakeSet("water", "lava", "bubble_column")
	bakeShaped    = bakeSet("snow", "farmland", "dirt_path", "lectern", "stonecutter",
		"enchanting_table", "end_portal_frame", "daylight_detector")
	bakeClear = bakeSet("ice", "frosted_ice", "slime_block", "honey_block")
)

func bakeSet(names ...string) map[string]bool {
	out := make(map[string]bool, len(names))
	for _, name := range names {
		out[name] = true
	}
	return out
}

// safeState bakes one state. Malformed input is reported with the state;
// errors reading assets pass through unchanged.
func (b *baker) safeState(text string) (state State, err error) {
	defer func() {
		switch p := recover().(type) {
		case nil:
		case bakeIOFault:
			err = p.err
		case bakeFault:
			err = fmt.Errorf("cannot bake block state %s: %s", text, p.message)
		case error:
			err = fmt.Errorf("cannot bake block state %s: %w", text, p)
		default:
			panic(p)
		}
	}()
	return b.state(text), nil
}

// check turns an asset error into a panic for safeState.
func (b *baker) check(err error) {
	if err == nil {
		return
	}
	if errors.Is(err, assets.ErrInvalidID) {
		bakeFail("%v", err)
	}
	panic(bakeIOFault{err})
}

func (b *baker) read(kind, name, ext string) []byte {
	data, err := b.assets.Read(kind, name, ext)
	b.check(err)
	return data
}

// json returns the object at kind/name.json, or nil when it is missing.
func (b *baker) json(kind, name string) *bakeObject {
	id, err := assets.ID(name)
	b.check(err)
	key := kind + "/" + id
	if known, ok := b.documents[key]; ok {
		return known
	}
	var object *bakeObject
	if data := b.read(kind, name, ".json"); data != nil {
		value, err := bakeDecode(data)
		if err == nil {
			var ok bool
			if object, ok = value.(*bakeObject); !ok {
				err = fmt.Errorf("expected an object, not %s", bakeKind(value))
			}
		}
		if err != nil {
			panic(bakeIOFault{fmt.Errorf("invalid JSON in %s: %w", key, err)})
		}
	}
	b.documents[key] = object
	return object
}

func bakeBare(id string) string {
	return strings.TrimPrefix(id, "minecraft:")
}

func (b *baker) state(text string) State {
	name := text
	bracket := strings.IndexByte(text, '[')
	if bracket >= 0 {
		name = text[:bracket]
	}
	name = bakeBare(name)
	props := bakePairs(b.defaults[name])
	if bracket >= 0 {
		if !strings.HasSuffix(text, "]") {
			bakeFail("Missing ]")
		}
		for key, value := range bakePairs(text[bracket+1 : len(text)-1]) {
			props[key] = value
		}
	}
	look := bakeLook{}
	if !bakeInvisible[name] && !bakeNoModel[name] {
		if own, ok := b.drawnInCode(name, props); ok {
			look = bakeLook{[][]Choice{{{Weight: 1, Model: b.add(own)}}}, own}
		} else {
			look = b.fromBlockstate(text, name, props)
		}
	}
	kind := 0
	if name == "lava" {
		kind = bakeLava
	} else if bakeAlwaysWet[name] || props["waterlogged"] == "true" {
		kind = bakeWater
	}
	fluid := [2]int{-1, -1}
	if kind != 0 {
		level := 0
		if name == "water" || name == "lava" {
			level = bakeInteger(props, "level", 0)
		}
		fluid = b.fluid(kind, level)
	}
	leaves := strings.HasSuffix(name, "leaves")
	cover := 0
	if !strings.HasSuffix(name, "shulker_box") && !leaves {
		cover = b.coverage(look.shape)
	}
	opaque := cover == 63
	shaped := strings.HasSuffix(name, "_slab") || strings.HasSuffix(name, "_stairs") || bakeShaped[name]
	dims := kind == bakeWater || leaves || name == "cobweb" || bakeClear[name]
	same := strings.Contains(name, "glass") || bakeClear[name] || strings.HasSuffix(name, "_grate") ||
		strings.HasSuffix(name, "bars")
	id, ok := b.names[name]
	if !ok {
		id = len(b.names)
		b.names[name] = id
	}
	block := 0
	if opaque || shaped {
		block = cover
	}
	return State{
		Name:   id,
		Opaque: bakeBit(opaque),
		Block:  block,
		Dims:   bakeBit(dims),
		Same:   bakeBit(same),
		Emit:   bakeEmission(name, props),
		Fluid:  kind,
		Open:   fluid[0],
		Full:   fluid[1],
		Parts:  look.parts,
	}
}

func bakeBit(value bool) int {
	if value {
		return 1
	}
	return 0
}

// bakePairs parses "key=value,key=value". Values may contain "=".
func bakePairs(text string) map[string]string {
	out := map[string]string{}
	for _, pair := range strings.Split(text, ",") {
		if pair == "" {
			continue
		}
		key, value, ok := strings.Cut(pair, "=")
		if !ok {
			bakeFail("expected property=value, not %s", pair)
		}
		out[key] = value
	}
	return out
}

func bakeInteger(props map[string]string, key string, fallback int) int {
	value, ok := props[key]
	if !ok {
		return fallback
	}
	n, err := strconv.ParseInt(value, 10, 32)
	if err != nil {
		bakeFail("property %s is not an integer: %q", key, value)
	}
	return int(n)
}

func (b *baker) fromBlockstate(text, name string, props map[string]string) bakeLook {
	data := b.json("blockstates", name)
	if data == nil {
		b.missing[text] = true
		return b.placeholder("")
	}
	var chosen []any
	if data.has("variants") {
		variants := bakeObjectOf(data.get("variants"))
		var first, match any
		for _, key := range variants.keys {
			value := variants.values[key]
			if first == nil {
				first = value
			}
			if bakeVariantMatches(bakePairs(key), props) {
				match = value
				break
			}
		}
		if match == nil { // an export without state properties still gets the first listed look
			b.missing[text+" (no matching variant)"] = true
			match = first
		}
		if match != nil {
			chosen = append(chosen, match)
		}
	}
	if data.has("multipart") {
		for _, part := range bakeArrayOf(data.get("multipart")) {
			rule := bakeObjectOf(part)
			if bakeMatches(rule.get("when"), props) {
				chosen = append(chosen, rule.get("apply"))
			}
		}
	}
	var parts [][]Choice
	var fixed, shape []bakeFace
	tints := func(index int) bakeVec { return b.tint(name, props, index) }
	for _, choice := range chosen {
		refs, ok := choice.([]any)
		if !ok {
			if choice == nil {
				bakeFail("multipart entry has nothing to apply")
			}
			refs = []any{choice}
		}
		baked := make([][]bakeFace, len(refs))
		drawn := false
		for i, ref := range refs {
			faces, ok := b.jsonModel(bakeObjectOf(ref), tints)
			baked[i] = faces
			drawn = drawn || !ok
		}
		if drawn {
			if name == "pitcher_crop" { // nothing grows in the upper half yet
				continue
			}
			b.missing[text+" (drawn in code)"] = true
			first := bakeObjectOf(refs[0])
			model := b.model(bakeString(bakeRequire(first, "model")))
			particle := model.textures["particle"]
			if particle == nil {
				return b.placeholder("")
			}
			return b.placeholder(bakeSprite(particle))
		}
		shape = append(shape, baked[0]...)
		if len(refs) == 1 {
			fixed = append(fixed, baked[0]...)
			continue
		}
		part := make([]Choice, len(refs))
		for i, ref := range refs {
			weight := 1
			if object := bakeObjectOf(ref); object.has("weight") {
				weight = bakeInt(object.get("weight"))
			}
			part[i] = Choice{Weight: weight, Model: b.add(baked[i])}
		}
		parts = append(parts, part)
	}
	if len(fixed) > 0 {
		parts = append(parts, []Choice{{Weight: 1, Model: b.add(fixed)}})
	}
	return bakeLook{parts, shape}
}

func bakeRequire(o *bakeObject, key string) any {
	if !o.has(key) {
		bakeFail("missing %q", key)
	}
	return o.get(key)
}

func bakeVariantMatches(wanted, props map[string]string) bool {
	for key, value := range wanted {
		if have, ok := props[key]; !ok || have != value {
			return false
		}
	}
	return true
}

func bakeMatches(when any, props map[string]string) bool {
	if when == nil {
		return true
	}
	if _, null := when.(bakeNull); null {
		return true
	}
	rule := bakeObjectOf(when)
	if len(rule.keys) == 0 {
		return true
	}
	if rule.has("OR") {
		for _, w := range bakeArrayOf(rule.get("OR")) {
			if bakeMatches(w, props) {
				return true
			}
		}
		return false
	}
	if rule.has("AND") {
		for _, w := range bakeArrayOf(rule.get("AND")) {
			if !bakeMatches(w, props) {
				return false
			}
		}
		return true
	}
	for _, key := range rule.keys {
		value, ok := props[key]
		wanted := bakeString(rule.values[key])
		not := strings.HasPrefix(wanted, "!")
		if not {
			wanted = wanted[1:]
		}
		if !ok || not == slices.Contains(bakeSplit(wanted, "|"), value) {
			return false
		}
	}
	return true
}

// bakeSplit is Java's String.split for a literal separator: trailing empty
// strings are dropped.
func bakeSplit(text, separator string) []string {
	out := strings.Split(text, separator)
	for len(out) > 0 && out[len(out)-1] == "" {
		out = out[:len(out)-1]
	}
	if len(out) == 0 && text == "" {
		return []string{""}
	}
	return out
}

func (b *baker) placeholder(sprite string) bakeLook {
	if sprite == "" || strings.HasPrefix(sprite, "#") {
		sprite = "missing"
	}
	tex := b.texture(sprite, false)
	var out []bakeFace
	for d := range 6 {
		out = bakeAddQuad(out, bakeCorners(d, bakeVec{3, 0, 3}, bakeVec{13, 12, 13}), bakeWhole, tex,
			bakeNormals[d], bakeWhite, -1, bakeAutoShade, 0, 0, 0)
	}
	return bakeLook{[][]Choice{{{Weight: 1, Model: b.add(out)}}}, out}
}

// coverage is a bit per direction whose whole cell side is covered by opaque
// texels.
func (b *baker) coverage(faces []bakeFace) int {
	mask := 0
	for d := range 6 {
		axis := 0
		if d < 2 {
			axis = 1
		} else if d < 4 {
			axis = 2
		}
		level := float64(d & 1)
		i, j := 0, 2
		if axis == 0 {
			i = 1
		}
		if axis == 2 {
			j = 1
		}
		count := 0
		var seen [256]bool
		for _, f := range faces {
			if f.facing != d || !b.solid[f.tex] {
				continue
			}
			var far bakeVec
			for k := range 3 {
				far[k] = f.p[k] + f.eu[k] + f.ev[k]
			}
			if math.Abs(f.p[axis]-level) > 1e-4 || math.Abs(far[axis]-level) > 1e-4 {
				continue
			}
			a0, a1 := bakeRint(f.p[i]*16), bakeRint(far[i]*16)
			b0, b1 := bakeRint(f.p[j]*16), bakeRint(far[j]*16)
			for a := max(min(a0, a1), 0); a < min(max(a0, a1), 16); a++ {
				for c := max(min(b0, b1), 0); c < min(max(b0, b1), 16); c++ {
					if !seen[a*16+c] {
						count++
						seen[a*16+c] = true
					}
				}
			}
		}
		if count == 256 {
			mask |= 1 << d
		}
	}
	return mask
}

func bakeRint(f float64) int {
	return bakeTruncate(math.RoundToEven(f))
}
