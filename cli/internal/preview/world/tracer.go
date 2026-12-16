package world

import "math"

// Go may fuse a multiply and an add into one rounding on arm64 or amd64 v3. Every product that
// feeds an addition is therefore converted to float32 first, which keeps Java's separate roundings.

// Constants Java folds in float32 precision.
var (
	f004, f075 float32 = .04, .75
	gammaScale         = 1 - f004
	gammaLift          = f075 * f004
)

// tracer casts single rays through a scene. Each goroutine owns one; a result stays in its fields
// until the next ray.
type tracer struct {
	red, green, blue float32
	distance         float32 // to the first mostly opaque surface, or 0

	s                            *Scene
	night, fullbright            bool
	brightness, eyeX, eyeY, eyeZ float32

	hits      int
	hitT      []float32
	hitAlpha  []float32
	hitQuad   []int
	hitRef    []int
	hitTexel  []int
	nearBlock [9]float32
	nearSky   [9]float32
	nearOpen  [9]float32
	nearSolid [9]bool

	lightR, lightG, lightB float32
}

func newTracer(scene *Scene, view View) *tracer {
	return &tracer{
		s: scene, night: view.Night, fullbright: view.Fullbright, brightness: float32(view.Brightness),
		// Subtracting first keeps full precision far from the world origin.
		eyeX: float32(view.X - float64(scene.ox)), eyeY: float32(view.Y - float64(scene.oy)), eyeZ: float32(view.Z - float64(scene.oz)),
		hitT: make([]float32, 16), hitAlpha: make([]float32, 16),
		hitQuad: make([]int, 16), hitRef: make([]int, 16), hitTexel: make([]int, 16),
	}
}

func (t *tracer) trace(dx, dy, dz float32) {
	t.red, t.green, t.blue, t.distance = 0, 0, 0, 0
	s := t.s
	ex, ey, ez := t.eyeX, t.eyeY, t.eyeZ
	nx, ny, nz := s.nx, s.ny, s.nz
	fnx, fny, fnz := float32(nx), float32(ny), float32(nz)
	flatX, flatY, flatZ := abs32(dx) < 1e-9, abs32(dy) < 1e-9, abs32(dz) < 1e-9
	tin, tout := float32(0), float32(1e9)
	if flatX {
		if ex < 0 || ex >= fnx {
			tout = -1
		}
	} else {
		a, b := -ex/dx, (fnx-ex)/dx
		tin, tout = max(tin, min(a, b)), min(tout, max(a, b))
	}
	if flatY {
		if ey < 0 || ey >= fny {
			tout = -1
		}
	} else {
		a, b := -ey/dy, (fny-ey)/dy
		tin, tout = max(tin, min(a, b)), min(tout, max(a, b))
	}
	if flatZ {
		if ez < 0 || ez >= fnz {
			tout = -1
		}
	} else {
		a, b := -ez/dz, (fnz-ez)/dz
		tin, tout = max(tin, min(a, b)), min(tout, max(a, b))
	}
	if tin >= tout {
		t.background(dx, dy, dz, 1)
		return
	}

	begin := tin + 1e-4
	cx := clampInt(floor32(ex+float32(dx*begin)), 0, nx-1)
	cy := clampInt(floor32(ey+float32(dy*begin)), 0, ny-1)
	cz := clampInt(floor32(ez+float32(dz*begin)), 0, nz-1)
	stepX, stepY, stepZ := sign(dx), sign(dy), sign(dz)
	deltaX, deltaY, deltaZ := float32(1e9), float32(1e9), float32(1e9)
	nextX, nextY, nextZ := float32(1e9), float32(1e9), float32(1e9)
	if !flatX {
		deltaX, nextX = abs32(1/dx), (float32(cx+max(stepX, 0))-ex)/dx
	}
	if !flatY {
		deltaY, nextY = abs32(1/dy), (float32(cy+max(stepY, 0))-ey)/dy
	}
	if !flatZ {
		deltaZ, nextZ = abs32(1/dz), (float32(cz+max(stepZ, 0))-ez)/dz
	}
	left := float32(1)
	sections := s.refStart
	starts := sections[s.section(cx, cy, cz)]
	for {
		axis := 2
		if nextX < nextY {
			if nextX < nextZ {
				axis = 0
			}
		} else if nextY < nextZ {
			axis = 1
		}
		leave := nextZ
		if axis == 0 {
			leave = nextX
		} else if axis == 1 {
			leave = nextY
		}
		if starts != nil {
			at := local(cx, cy, cz)
			if from, to := starts[at], starts[at+1]; from < to {
				t.collect(int(from), int(to), dx, dy, dz, max(tin-1e-4, .02), leave+1e-4)
				for i := 0; i < t.hits; i++ {
					alpha, d := t.hitAlpha[i], t.hitT[i]
					if t.distance == 0 && alpha > .5 {
						t.distance = d
					}
					q, texel := t.hitQuad[i], t.hitTexel[i]
					f := q * qf
					px := s.texels[s.quadI[q*qi+iTex]]
					t.shade(q, t.hitRef[i], ex+float32(dx*d), ey+float32(dy*d), ez+float32(dz*d))
					part := left * alpha
					t.red += float32(float32(px[texel]) / 255 * s.quadF[f+fTint] * t.lightR * part)
					t.green += float32(float32(px[texel+1]) / 255 * s.quadF[f+fTint+1] * t.lightG * part)
					t.blue += float32(float32(px[texel+2]) / 255 * s.quadF[f+fTint+2] * t.lightB * part)
					left *= 1 - alpha
					if left < .01 {
						return
					}
				}
			}
		}
		tin = leave
		var crossed bool
		switch axis {
		case 0:
			cx += stepX
			nextX += deltaX
			if cx < 0 || cx >= nx {
				t.background(dx, dy, dz, left)
				return
			}
			crossed = cx&15 == sectionEntry(stepX)
		case 1:
			cy += stepY
			nextY += deltaY
			if cy < 0 || cy >= ny {
				t.background(dx, dy, dz, left)
				return
			}
			crossed = cy&15 == sectionEntry(stepY)
		default:
			cz += stepZ
			nextZ += deltaZ
			if cz < 0 || cz >= nz {
				t.background(dx, dy, dz, left)
				return
			}
			crossed = cz&15 == sectionEntry(stepZ)
		}
		if crossed {
			starts = sections[s.section(cx, cy, cz)]
		}
	}
}

func sign(v float32) int {
	if v > 0 {
		return 1
	}
	return -1
}

// sectionEntry is the local coordinate a step lands on when it enters a new section.
func sectionEntry(step int) int {
	if step > 0 {
		return 0
	}
	return 15
}

// collect gathers one cell's surfaces along the ray, nearest first.
func (t *tracer) collect(from, to int, dx, dy, dz, near, far float32) {
	t.hits = 0
	s := t.s
	qf32, refs := s.quadF, s.refs
	for ref := from; ref < to; ref++ {
		r := ref * 4
		model := refs[r]
		ox, oy, oz := t.eyeX-float32(refs[r+1]), t.eyeY-float32(refs[r+2]), t.eyeZ-float32(refs[r+3])
		for q, end := int(s.modelStart[model]), int(s.modelStart[model+1]); q < end; q++ {
			f := qf32[q*qf : q*qf+qf]
			nx, ny, nz := f[fN], f[fN+1], f[fN+2]
			facing := float32(nx*dx) + float32(ny*dy) + float32(nz*dz)
			if facing >= -1e-7 {
				continue
			}
			px, py, pz := f[fP], f[fP+1], f[fP+2]
			d := (float32(nx*(px-ox)) + float32(ny*(py-oy)) + float32(nz*(pz-oz))) / facing
			if d < near || d > far {
				continue
			}
			x, y, z := ox+float32(dx*d)-px, oy+float32(dy*d)-py, oz+float32(dz*d)-pz
			a := (float32(x*f[fEU]) + float32(y*f[fEU+1]) + float32(z*f[fEU+2])) / f[fLU]
			if !(a >= 0 && a <= 1) {
				continue
			}
			b := (float32(x*f[fEV]) + float32(y*f[fEV+1]) + float32(z*f[fEV+2])) / f[fLV]
			if !(b >= 0 && b <= 1) || t.culled(q, r) {
				continue
			}
			tex := s.quadI[q*qi+iTex]
			w, h := int(s.texW[tex]), int(s.texH[tex])
			u := f[fUV] + float32(a*f[fUV+2]) + float32(b*f[fUV+4])
			v := f[fUV+1] + float32(a*f[fUV+3]) + float32(b*f[fUV+5])
			texel := (clampInt(floor32(v*float32(h)), 0, h-1)*w + clampInt(floor32(u*float32(w)), 0, w-1)) * 4
			if alpha := s.texels[tex][texel+3]; alpha >= 26 {
				opacity := float32(1)
				if s.partial[tex] {
					opacity = float32(alpha) / 255
				}
				t.add(d, q, r, texel, opacity)
			}
		}
	}
}

// add keeps hits sorted; coplanar layers, such as grass over dirt, show the one the client draws last.
func (t *tracer) add(d float32, quad, ref, texel int, alpha float32) {
	if t.hits == len(t.hitT) {
		n := t.hits * 2
		t.hitT, t.hitAlpha = grow(t.hitT, n), grow(t.hitAlpha, n)
		t.hitQuad, t.hitRef, t.hitTexel = grow(t.hitQuad, n), grow(t.hitRef, n), grow(t.hitTexel, n)
	}
	i := t.hits
	t.hits++
	for ; i > 0 && d <= t.hitT[i-1]+1e-5; i-- {
		t.hitT[i], t.hitAlpha[i] = t.hitT[i-1], t.hitAlpha[i-1]
		t.hitQuad[i], t.hitRef[i], t.hitTexel[i] = t.hitQuad[i-1], t.hitRef[i-1], t.hitTexel[i-1]
	}
	t.hitT[i], t.hitAlpha[i], t.hitQuad[i], t.hitRef[i], t.hitTexel[i] = d, alpha, quad, ref, texel
}

func grow[T any](a []T, n int) []T {
	b := make([]T, n)
	copy(b, a)
	return b
}

// culled reports whether the client would have dropped this face: hidden between panes of the
// same glass, or inside a fluid.
func (t *tracer) culled(quad, r int) bool {
	s := t.s
	cull := int(s.quadI[quad*qi+iCull])
	if cull < 0 {
		return false
	}
	x, y, z := int(s.refs[r+1]), int(s.refs[r+2]), int(s.refs[r+3])
	X, Y, Z := x+stepX[cull], y+stepY[cull], z+stepZ[cull]
	if !s.inside(X, Y, Z) {
		return false
	}
	next := s.cell(X, Y, Z)
	if next < 0 {
		return false
	}
	if fluid := s.quadI[quad*qi+iFluid]; fluid != 0 {
		return s.stateFluid[next] == fluid || cull != 1 && s.opaque[next]
	}
	own := s.cell(x, y, z)
	return own >= 0 && s.same[own] && s.stateName[next] == s.stateName[own]
}

// shade leaves smooth block and sky light with corner occlusion and per-face shade in the light fields.
func (t *tracer) shade(quad, r int, px, py, pz float32) {
	s := t.s
	f, i := s.quadF[quad*qf:quad*qf+qf], s.quadI[quad*qi:quad*qi+qi]
	rx, ry, rz := int(s.refs[r+1]), int(s.refs[r+2]), int(s.refs[r+3])
	shade := f[fShade]
	if i[iAO] < 0 { // the client lights code-drawn blocks and entities once, however far they reach
		fixed := i[iAO] == -2 // a display's brightness override, held as block | sky << 4
		var c, glow int
		if fixed {
			c = int(i[iGlow])
		} else {
			c, glow = s.sample(rx, ry, rz), int(i[iGlow])
		}
		t.lightmap(float32(max(c&15, glow)), float32(c>>4&15), shade)
		return
	}
	x, y, z := floor32(px-float32(f[fN]*1e-3)), floor32(py-float32(f[fN+1]*1e-3)), floor32(pz-float32(f[fN+2]*1e-3))
	facing := int(i[iFacing])
	axis, out := 0, -1
	if facing < 2 {
		axis = 1
	} else if facing < 4 {
		axis = 2
	}
	if facing&1 != 0 {
		out = 1
	}
	var ax, ay, az int
	switch axis {
	case 0:
		ax = out
	case 1:
		ay = out
	default:
		az = out
	}
	flat := abs32(f[fN+axis]) > .999
	if flat {
		along := pz - float32(rz)
		if axis == 0 {
			along = px - float32(rx)
		} else if axis == 1 {
			along = py - float32(ry)
		}
		if abs32(along-float32(floor32(along+.5))) < 2e-3 && s.sample(x+ax, y+ay, z+az)&256 == 0 {
			x, y, z = x+ax, y+ay, z+az
		}
	}
	centre := s.sample(x, y, z)
	block, sky, occlusion := float32(centre&15), float32(centre>>4&15), float32(1)
	if flat && i[iAO] != 0 && i[iGlow] == 0 {
		// The two axes across the face: y and z, x and z, or x and y.
		fu, fv := px-float32(x), pz-float32(z)
		if axis == 0 {
			fu = py - float32(y)
		}
		if axis == 2 {
			fv = py - float32(y)
		}
		fu, fv = clamp32(fu), clamp32(fv)
		for a, n := 0, 0; a < 3; a++ {
			for b := 0; b < 3; b, n = b+1, n+1 {
				var c int
				switch axis {
				case 0:
					c = s.sample(x, y+a-1, z+b-1)
				case 1:
					c = s.sample(x+a-1, y, z+b-1)
				default:
					c = s.sample(x+a-1, y+b-1, z)
				}
				solid := c&256 != 0
				if solid || c&255 == 0 {
					t.nearBlock[n], t.nearSky[n] = block, sky
				} else {
					t.nearBlock[n], t.nearSky[n] = float32(c&15), float32(c>>4&15)
				}
				t.nearOpen[n] = 1
				if solid {
					t.nearOpen[n] = .2
				}
				t.nearSolid[n] = solid
			}
		}
		t.nearOpen[4] = 1
		block, sky, occlusion = 0, 0, 0
		for a := 0; a < 2; a++ {
			for b := 0; b < 2; b++ {
				side, other := a*6+1, 3+b*2
				corner := a*6 + b*2
				if t.nearSolid[side] && t.nearSolid[other] {
					corner = side
				}
				wu, wv := 1-fu, 1-fv
				if a != 0 {
					wu = fu
				}
				if b != 0 {
					wv = fv
				}
				w := wu * wv / 4
				block += float32(w * (t.nearBlock[4] + t.nearBlock[side] + t.nearBlock[other] + t.nearBlock[corner]))
				sky += float32(w * (t.nearSky[4] + t.nearSky[side] + t.nearSky[other] + t.nearSky[corner]))
				occlusion += float32(w * (t.nearOpen[4] + t.nearOpen[side] + t.nearOpen[other] + t.nearOpen[corner]))
			}
		}
	}
	if i[iFluid] == 2 {
		t.lightR, t.lightG, t.lightB = 1, 1, 1
		return
	}
	t.lightmap(max(block, float32(i[iGlow])), sky, shade*occlusion)
}

// lightmap follows the client's: block light is warm and falls off steeply, night sky light is dim and blue.
func (t *tracer) lightmap(block, sky, scale float32) {
	if t.fullbright {
		t.lightR, t.lightG, t.lightB = scale, scale, scale
		return
	}
	dim, red, green := float32(1), float32(1), float32(1)
	if t.night {
		dim, red, green = .24, .62, .68
	}
	b, k := curve(block)*1.45, curve(sky)*dim
	t.lightR = t.gamma(b+float32(red*k)) * scale
	t.lightG = t.gamma(float32(b*(float32((float32(b*.6)+.4)*.6)+.4))+float32(green*k)) * scale
	t.lightB = t.gamma(float32(b*(float32(b*b*.6)+.4))+k) * scale
}

func curve(level float32) float32 {
	l := clamp32(level / 15)
	return l / (4 - float32(3*l))
}

func (t *tracer) gamma(v float32) float32 {
	v = clamp32(float32(v*gammaScale) + gammaLift)
	i := 1 - v
	return float32(v*(1-t.brightness)) + float32((1-float32(i*i*i*i))*t.brightness)
}

func (t *tracer) background(dx, dy, dz, left float32) {
	var k float32
	if dy < 0 {
		k = min(1, -dy*6)
	} else {
		k = float32(math.Sqrt(float64(min(dy, 1))))
	}
	if t.night {
		r, g, b := float32(.015), float32(.018), float32(.045)
		if dy < 0 {
			r, g, b = .03, .035, .05
		}
		t.red += float32(left * (float32(.085*(1-k)) + float32(r*k)))
		t.green += float32(left * (float32(.10*(1-k)) + float32(g*k)))
		t.blue += float32(left * (float32(.17*(1-k)) + float32(b*k)))
	} else {
		r, g, b := float32(.47), float32(.65), float32(1)
		if dy < 0 {
			r, g, b = .55, .62, .70
		}
		t.red += float32(left * (float32(.75*(1-k)) + float32(r*k)))
		t.green += float32(left * (float32(.85*(1-k)) + float32(g*k)))
		t.blue += float32(left * (1 - k + float32(b*k)))
	}
}

// floor32 rounds down like the Java helper, through a saturating (int) cast.
func floor32(v float32) int {
	i := javaInt32(v)
	if v < float32(i) {
		return int(i - 1)
	}
	return int(i)
}

func javaInt32(v float32) int32 {
	switch {
	case v != v:
		return 0
	case v >= math.MaxInt32:
		return math.MaxInt32
	case v <= math.MinInt32:
		return math.MinInt32
	}
	return int32(v)
}

func abs32(v float32) float32 { return math.Float32frombits(math.Float32bits(v) &^ (1 << 31)) }

func clamp32(v float32) float32 { return min(1, max(v, 0)) }

func clampInt(v, lo, hi int) int { return min(hi, max(v, lo)) }
