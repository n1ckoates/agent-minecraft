package world

import (
	"math"
	"slices"
	"strings"
)

// Products are converted to float64 before they are summed so the compiler
// cannot fuse them into multiply-adds. Every platform then rounds as the
// original Java baker did.

type bakeVec [3]float64

type bakeMatrix [3][3]float64

// bakeFace is a quad still in float64. p is the top left corner, eu and ev
// its edges, uv the four corners' coordinates in corner order.
type bakeFace struct {
	p, eu, ev, n bakeVec
	uv           [4][2]float64
	tint         bakeVec
	shade        float64
	tex          int
	cull         int
	glow         int
	ao           int
	fluid        int
	facing       int
}

// bakeAutoShade lets a quad's shade follow its facing.
const bakeAutoShade = -1.0

var (
	bakeDirs    = []string{"down", "up", "north", "south", "west", "east"}
	bakeNormals = [6]bakeVec{{0, -1, 0}, {0, 1, 0}, {0, 0, -1}, {0, 0, 1}, {-1, 0, 0}, {1, 0, 0}}
	bakeShade   = [6]float64{0.5, 1, 0.8, 0.8, 0.6, 0.6}
	bakeWhite   = bakeVec{1, 1, 1}
	bakeCentre  = bakeVec{8, 8, 8}
	bakeWhole   = [4][2]float64{{0, 0}, {0, 1}, {1, 1}, {1, 0}}
)

// Java's Math.toRadians factor.
const bakeDegrees = 0.017453292519943295

func bakeRotation(axis byte, degrees float64) bakeMatrix {
	radians := float64(degrees * bakeDegrees)
	c, s := bakeCos(radians), bakeSin(radians)
	switch axis {
	case 'x':
		return bakeMatrix{{1, 0, 0}, {0, c, -s}, {0, s, c}}
	case 'y':
		return bakeMatrix{{c, 0, s}, {0, 1, 0}, {-s, 0, c}}
	case 'z':
		return bakeMatrix{{c, -s, 0}, {s, c, 0}, {0, 0, 1}}
	}
	bakeFail("unknown rotation axis %c", axis)
	return bakeMatrix{}
}

func (m bakeMatrix) apply(v bakeVec) bakeVec {
	var out bakeVec
	for i := range 3 {
		out[i] = float64(m[i][0]*v[0]) + float64(m[i][1]*v[1]) + float64(m[i][2]*v[2])
	}
	return out
}

func (m bakeMatrix) compose(b bakeMatrix) bakeMatrix {
	var out bakeMatrix
	for i := range 3 {
		for j := range 3 {
			out[i][j] = float64(m[i][0]*b[0][j]) + float64(m[i][1]*b[1][j]) + float64(m[i][2]*b[2][j])
		}
	}
	return out
}

// about turns v around o.
func (m bakeMatrix) about(v, o bakeVec) bakeVec {
	r := m.apply(bakeVec{v[0] - o[0], v[1] - o[1], v[2] - o[2]})
	return bakeVec{r[0] + o[0], r[1] + o[1], r[2] + o[2]}
}

func bakeDot(a, b bakeVec) float64 {
	return float64(a[0]*b[0]) + float64(a[1]*b[1]) + float64(a[2]*b[2])
}

func bakeNearest(n bakeVec) int {
	best := 0
	for d := 1; d < 6; d++ {
		if bakeDot(n, bakeNormals[d]) > bakeDot(n, bakeNormals[best]) {
			best = d
		}
	}
	return best
}

// bakeProject is where a point lands on a face's texture when the model
// gives no UVs.
func bakeProject(d int, p bakeVec) [2]float64 {
	x, y, z := p[0], p[1], p[2]
	switch d {
	case 0:
		return [2]float64{x, 16 - z}
	case 1:
		return [2]float64{x, z}
	case 2:
		return [2]float64{16 - x, 16 - y}
	case 3:
		return [2]float64{x, 16 - y}
	case 4:
		return [2]float64{z, 16 - y}
	}
	return [2]float64{16 - z, 16 - y}
}

func bakeUnproject(d int, u, v float64) bakeVec {
	switch d {
	case 0:
		return bakeVec{u, 0, 16 - v}
	case 1:
		return bakeVec{u, 16, v}
	case 2:
		return bakeVec{16 - u, 16 - v, 0}
	case 3:
		return bakeVec{u, 16 - v, 16}
	case 4:
		return bakeVec{0, 16 - v, u}
	}
	return bakeVec{16, 16 - v, 16 - u}
}

// bakeCorners lists top left, bottom left, bottom right and top right as
// seen from outside.
func bakeCorners(d int, a, b bakeVec) [4]bakeVec {
	x0, y0, z0, x1, y1, z1 := a[0], a[1], a[2], b[0], b[1], b[2]
	switch d {
	case 0:
		return [4]bakeVec{{x0, y0, z1}, {x0, y0, z0}, {x1, y0, z0}, {x1, y0, z1}}
	case 1:
		return [4]bakeVec{{x0, y1, z0}, {x0, y1, z1}, {x1, y1, z1}, {x1, y1, z0}}
	case 2:
		return [4]bakeVec{{x1, y1, z0}, {x1, y0, z0}, {x0, y0, z0}, {x0, y1, z0}}
	case 3:
		return [4]bakeVec{{x0, y1, z1}, {x0, y0, z1}, {x1, y0, z1}, {x1, y1, z1}}
	case 4:
		return [4]bakeVec{{x0, y1, z0}, {x0, y0, z0}, {x0, y0, z1}, {x0, y1, z1}}
	}
	return [4]bakeVec{{x1, y1, z1}, {x1, y0, z1}, {x1, y0, z0}, {x1, y1, z0}}
}

// bakeAddQuad appends a quad unless it has no area. Points are corners in
// 16ths and UVs in 0..1, ordered as bakeCorners. ao is 1 for smooth, 0 for
// flat and -1 for lit by its own block only.
func bakeAddQuad(out []bakeFace, points [4]bakeVec, uv [4][2]float64, tex int, normal, tint bakeVec,
	cull int, shade float64, glow, ao, fluid int) []bakeFace {
	var p [4]bakeVec
	var eu, ev bakeVec
	for i := range 3 {
		for k := range 4 {
			p[k][i] = points[k][i] / 16
		}
		eu[i] = p[3][i] - p[0][i]
		ev[i] = p[1][i] - p[0][i]
	}
	n := bakeVec{
		float64(ev[1]*eu[2]) - float64(ev[2]*eu[1]),
		float64(ev[2]*eu[0]) - float64(ev[0]*eu[2]),
		float64(ev[0]*eu[1]) - float64(ev[1]*eu[0]),
	}
	size := math.Sqrt(bakeDot(n, n))
	if size < 1e-9 {
		return out
	}
	n = bakeVec{n[0] / size, n[1] / size, n[2] / size}
	if bakeDot(n, normal) < 0 {
		n = bakeVec{-n[0], -n[1], -n[2]}
	}
	facing := bakeNearest(n)
	if shade == bakeAutoShade {
		shade = bakeShade[facing]
	}
	return append(out, bakeFace{p: p[0], eu: eu, ev: ev, n: n, uv: uv, tint: tint, shade: shade,
		tex: tex, cull: cull, glow: glow, ao: ao, fluid: fluid, facing: facing})
}

// add stores finished quads as a model and returns its index.
func (b *baker) add(faces []bakeFace) int {
	quads := make([]Quad, len(faces))
	for i, f := range faces {
		o, u, v := f.uv[0], f.uv[3], f.uv[1]
		quads[i] = Quad{
			P: bakeV(f.p), EU: bakeV(f.eu), EV: bakeV(f.ev), N: bakeV(f.n),
			U: float32(o[0]), V: float32(o[1]),
			UU: float32(u[0] - o[0]), UV: float32(u[1] - o[1]),
			VU: float32(v[0] - o[0]), VV: float32(v[1] - o[1]),
			Tint: bakeV(f.tint), Shade: float32(f.shade),
			Tex: f.tex, Cull: f.cull, Glow: f.glow, AO: f.ao, Fluid: f.fluid, Facing: f.facing,
		}
	}
	b.models = append(b.models, quads)
	return len(b.models) - 1
}

func bakeV(v bakeVec) V {
	return V{X: float32(v[0]), Y: float32(v[1]), Z: float32(v[2])}
}

// ---------------------------------------------------------------- JSON models

// bakeModel is a model with its parents' textures and elements merged in.
type bakeModel struct {
	textures    map[string]any
	elements    []any
	hasElements bool
	ao          bool
}

func (b *baker) model(id string) *bakeModel {
	if known := b.merged[id]; known != nil {
		return known
	}
	made := &bakeModel{textures: map[string]any{}, ao: true}
	aoSet := false
	seen := map[string]bool{}
	name, more := id, true
	for more && name != "" && !strings.HasPrefix(bakeBare(name), "builtin") {
		if seen[name] {
			b.missing["model "+id+" (its parents form a loop)"] = true
			break
		}
		seen[name] = true
		data := b.json("models", name)
		if data == nil {
			b.missing["model "+name] = true
			break
		}
		if data.has("textures") {
			textures := bakeObjectOf(data.get("textures"))
			for _, key := range textures.keys {
				if _, ok := made.textures[key]; !ok {
					made.textures[key] = textures.values[key]
				}
			}
		}
		if !made.hasElements && data.has("elements") {
			made.elements = bakeArrayOf(data.get("elements"))
			made.hasElements = true
		}
		if !aoSet && data.has("ambientocclusion") {
			made.ao = bakeBool(data.get("ambientocclusion"))
			aoSet = true
		}
		more = data.has("parent")
		if more {
			name = bakeString(data.get("parent"))
		}
	}
	b.merged[id] = made
	return made
}

func bakeVec3(value any) bakeVec {
	n := bakeNumbers(value)
	if len(n) < 3 {
		bakeFail("expected 3 numbers, not %d", len(n))
	}
	return bakeVec{n[0], n[1], n[2]}
}

func bakeDirection(name string) int {
	d := slices.Index(bakeDirs, name)
	if d < 0 {
		bakeFail("unknown model direction %s", name)
	}
	return d
}

// jsonModel returns the quads of one blockstate model reference, and false
// when the model has no elements.
func (b *baker) jsonModel(ref *bakeObject, tints func(int) bakeVec) ([]bakeFace, bool) {
	model := b.model(bakeString(bakeRequire(ref, "model")))
	if !model.hasElements {
		return nil, false
	}
	// 0 - x rather than -x, so an absent turn does not become a negative zero.
	turn := bakeRotation('y', 0-bakeNumber(ref, "y")).compose(
		bakeRotation('x', 0-bakeNumber(ref, "x")).compose(bakeRotation('z', 0-bakeNumber(ref, "z"))))
	uvlock := bakeFlag(ref, "uvlock", false)
	out := []bakeFace{}
	for _, item := range model.elements {
		el := bakeObjectOf(item)
		if !el.has("faces") {
			continue
		}
		a, z := bakeVec3(el.get("from")), bakeVec3(el.get("to"))
		var local *bakeMatrix
		origin, scale := bakeCentre, bakeVec{1, 1, 1}
		if el.has("rotation") {
			spin := bakeObjectOf(el.get("rotation"))
			if spin.has("origin") {
				origin = bakeVec3(spin.get("origin"))
			}
			var m bakeMatrix
			if spin.has("axis") {
				axis := bakeString(spin.get("axis"))
				if axis == "" {
					bakeFail("empty rotation axis")
				}
				m = bakeRotation(axis[0], bakeNumber(spin, "angle"))
			} else {
				m = bakeRotation('z', bakeNumber(spin, "z")).compose(
					bakeRotation('y', bakeNumber(spin, "y")).compose(bakeRotation('x', bakeNumber(spin, "x"))))
			}
			local = &m
			if bakeFlag(spin, "rescale", false) {
				for i := range 3 {
					scale[i] = 1 / math.Max(math.Abs(m[0][i]), math.Max(math.Abs(m[1][i]), math.Abs(m[2][i])))
				}
			}
		}
		shade := bakeAutoShade
		if !bakeFlag(el, "shade", true) {
			shade = 1
		}
		if el.has("shade_direction_override") {
			if override := slices.Index(bakeDirs, bakeString(el.get("shade_direction_override"))); override >= 0 {
				shade = bakeShade[override]
			}
		}
		glow := bakeTruncate(bakeNumber(el, "light_emission"))
		faces := bakeObjectOf(el.get("faces"))
		for _, side := range faces.keys {
			d := bakeDirection(side)
			face := bakeObjectOf(faces.values[side])
			pts := bakeCorners(d, a, z)
			uv := bakeFaceUV(face, d, pts)
			if uvlock {
				turned := bakeNearest(turn.apply(bakeNormals[d]))
				o := bakeProject(turned, turn.about(bakeUnproject(d, 0, 0), bakeCentre))
				e := bakeProject(turned, turn.about(bakeUnproject(d, 1, 0), bakeCentre))
				f := bakeProject(turned, turn.about(bakeUnproject(d, 0, 1), bakeCentre))
				for i := range 4 {
					u, w := uv[i][0], uv[i][1]
					uv[i] = [2]float64{
						float64(o[0]+float64(u*(e[0]-o[0]))) + float64(w*(f[0]-o[0])),
						float64(o[1]+float64(u*(e[1]-o[1]))) + float64(w*(f[1]-o[1])),
					}
				}
			}
			normal := bakeNormals[d]
			if local != nil {
				for i := range 4 {
					q := pts[i]
					pts[i] = local.about(bakeVec{
						float64((q[0]-origin[0])*scale[0]) + origin[0],
						float64((q[1]-origin[1])*scale[1]) + origin[1],
						float64((q[2]-origin[2])*scale[2]) + origin[2],
					}, origin)
				}
				normal = local.apply(normal)
			}
			for i := range 4 {
				pts[i] = turn.about(pts[i], bakeCentre)
				uv[i] = [2]float64{uv[i][0] / 16, uv[i][1] / 16}
			}
			cull := -1
			if face.has("cullface") {
				cull = bakeNearest(turn.apply(bakeNormals[bakeDirection(bakeString(face.get("cullface")))]))
			}
			index := -1
			if face.has("tintindex") {
				index = bakeInt(face.get("tintindex"))
			}
			tex := b.faceTexture(face.get("texture"), model.textures)
			tint := bakeWhite
			if index >= 0 {
				tint = tints(index)
			}
			ao := 0
			if model.ao {
				ao = 1
			}
			out = bakeAddQuad(out, pts, uv, tex, turn.apply(normal), tint, cull, shade, glow, ao, 0)
		}
	}
	return out, true
}

func bakeFaceUV(face *bakeObject, d int, pts [4]bakeVec) [4][2]float64 {
	var r []float64
	if face.has("uv") {
		r = bakeNumbers(face.get("uv"))
		if len(r) < 4 {
			bakeFail("expected 4 UV numbers, not %d", len(r))
		}
	} else {
		from, to := bakeProject(d, pts[0]), bakeProject(d, pts[2])
		r = []float64{from[0], from[1], to[0], to[1]}
	}
	uv := [4][2]float64{{r[0], r[1]}, {r[0], r[3]}, {r[2], r[3]}, {r[2], r[1]}}
	step := bakeFloorDiv(bakeTruncate(bakeNumber(face, "rotation")), 90)
	var out [4][2]float64
	for i := range 4 {
		out[i] = uv[bakeFloorMod(i+step, 4)]
	}
	return out
}

func bakeFloorDiv(a, b int) int {
	q := a / b
	if (a%b != 0) && ((a < 0) != (b < 0)) {
		q--
	}
	return q
}

func bakeFloorMod(a, b int) int {
	return a - bakeFloorDiv(a, b)*b
}

func (b *baker) faceTexture(ref any, textures map[string]any) int {
	translucent := false
	tex := "missing"
	for i := 0; i < 16 && ref != nil; i++ {
		if object, ok := ref.(*bakeObject); ok {
			translucent = bakeFlag(object, "force_translucent", false)
		}
		tex = bakeSprite(ref)
		if _, known := textures[tex]; !strings.HasPrefix(tex, "#") && !known { // heavy_core leaves its "#" out
			break
		}
		ref = textures[strings.TrimLeft(tex, "#")]
		tex = "missing"
	}
	return b.texture(tex, translucent)
}
