package item

import (
	"image"
	"math"
	"sort"
)

const near = .05

// canvas holds supersampled colour and depth, with nearest-texel sampling as in game.
type canvas struct {
	width, height  int
	ss, w, h       int
	rgb            []float32
	depth          []float64 // Larger is nearer.
	perspectiveOn  bool
	scale, cx, cy  float64
	x0, y0, x1, y1 int
}

func newCanvas(width, height, ss int) *canvas {
	c := &canvas{width: width, height: height, ss: ss, w: width * ss, h: height * ss}
	c.rgb = make([]float32, c.w*c.h*3)
	c.depth = make([]float64, c.w*c.h)
	for i := range c.depth {
		c.depth[i] = math.Inf(-1)
	}
	c.x1, c.y1 = c.w, c.h
	return c
}

// backdrop is a mid slate, lighter behind the subject, so both black and white items keep their
// outline.
func (c *canvas) backdrop() {
	i := 0
	for y := 0; y < c.h; y++ {
		for x := 0; x < c.w; x++ {
			dx, dy := (float64(x)+.5)/float64(c.w)-.5, (float64(y)+.5)/float64(c.h)-.46
			t := math.Min(1, math.Sqrt(float64(dx*dx)+float64(dy*dy))*1.5)
			c.rgb[i] = float32(126 - float64(58*t))
			c.rgb[i+1] = float32(132 - float64(60*t))
			c.rgb[i+2] = float32(143 - float64(62*t))
			i += 3
		}
	}
}

// slot paints the inventory slot's own colours: a dark top-left bevel, a light bottom-right one.
func (c *canvas) slot(pixel float64) {
	left, top := float64(c.width)/2-float64(9*pixel), float64(c.height)/2-float64(9*pixel)
	for y := 0; y < c.h; y++ {
		for x := 0; x < c.w; x++ {
			u := javaInt(math.Floor(((float64(x)+.5)/float64(c.ss) - left) / pixel))
			v := javaInt(math.Floor(((float64(y)+.5)/float64(c.ss) - top) / pixel))
			if u < 0 || v < 0 || u > 17 || v > 17 {
				continue
			}
			dark := u == 0 && v < 17 || v == 0 && u < 17
			light := u == 17 && v > 0 || v == 17 && u > 0
			value := float32(139)
			if dark {
				value = 55
			} else if light {
				value = 255
			}
			at := (y*c.w + x) * 3
			c.rgb[at], c.rgb[at+1], c.rgb[at+2] = value, value, value
		}
	}
}

func (c *canvas) clip(half float64) {
	ss := float64(c.ss)
	c.x0 = max(0, javaRound((float64(c.width)/2-half)*ss))
	c.x1 = min(c.w, javaRound((float64(c.width)/2+half)*ss))
	c.y0 = max(0, javaRound((float64(c.height)/2-half)*ss))
	c.y1 = min(c.h, javaRound((float64(c.height)/2+half)*ss))
}

func (c *canvas) orthographic(pixelsPerBlock, x, y float64) {
	c.perspectiveOn = false
	c.scale = pixelsPerBlock * float64(c.ss)
	c.cx, c.cy = x, y
}

// perspective sets a vertical field of view, as in game, widened for images narrower than 16:9 so
// the hand stays in.
func (c *canvas) perspective(fov float64) {
	c.perspectiveOn = true
	c.scale = math.Min(float64(c.h), float64(c.w*9)/16) / 2 / math.Tan(fov/2*degrees)
}

// vertex is a camera-space position followed by its texture coordinates.
type vertex = [5]float64

type face struct {
	v       []vertex
	t       *Texture
	lit     vec3
	blended bool
	far     float64
}

func (c *canvas) draw(scene []posed, camera mat) {
	var blended []face
	for _, posed := range scene {
		q := posed.quad
		m := multiply(camera, posed.pose)
		v := make([]vertex, 4)
		far := 0.0
		for i := 0; i < 4; i++ {
			p := apply(m, q.P[i][0], q.P[i][1], q.P[i][2])
			v[i] = vertex{p[0], p[1], p[2], q.UV[i][0], q.UV[i][1]}
			far -= p[2] / 4
		}
		n := q.Normal
		o, e := apply(m, 0, 0, 0), apply(m, n[0], n[1], n[2])
		nx, ny, nz := e[0]-o[0], e[1]-o[1], e[2]-o[2]
		length, light := math.Max(1e-9, math.Sqrt(float64(nx*nx)+float64(ny*ny)+float64(nz*nz))), 0.0
		for _, l := range posed.lights {
			light += math.Max(0, (float64(nx*l[0])+float64(ny*l[1])+float64(nz*l[2]))/length)
		}
		light = math.Min(1, float64(light*.6)+.4)
		if posed.glows && q.Emission > 0 {
			light = math.Max(light, .4+float64(.6*float64(q.Emission))/15)
		}
		lit := vec3{
			float64(q.Tint>>16&255) / 255 * light, float64(q.Tint>>8&255) / 255 * light, float64(q.Tint&255) / 255 * light,
		}
		if c.perspectiveOn {
			v = nearClip(v)
		}
		if len(v) < 3 || q.Culled && c.away(v) {
			continue
		}
		if c.fill(face{v, q.Texture, lit, false, far}) {
			blended = append(blended, face{v, q.Texture, lit, true, far})
		}
	}
	sort.SliceStable(blended, func(i, j int) bool { return blended[i].far > blended[j].far })
	for _, f := range blended {
		c.fill(f)
	}
}

func nearClip(v []vertex) []vertex {
	var out []vertex
	for i := range v {
		a, b := v[i], v[(i+1)%len(v)]
		da, db := -a[2]-near, -b[2]-near
		if da >= 0 {
			out = append(out, a)
		}
		if (da >= 0) != (db >= 0) {
			var c vertex
			for k := 0; k < 5; k++ {
				c[k] = a[k] + float64((b[k]-a[k])*da)/(da-db)
			}
			out = append(out, c)
		}
	}
	return out
}

func (c *canvas) project(v vertex) [6]float64 {
	k, q, z := c.scale, 1.0, v[2]
	if c.perspectiveOn {
		k = c.scale / -v[2]
		q = 1 / -v[2]
		z = q
	}
	return [6]float64{float64(c.w)/2 + float64((v[0]-c.cx)*k), float64(c.h)/2 - float64((v[1]-c.cy)*k), q, z, v[3] * q, v[4] * q}
}

func (c *canvas) away(v []vertex) bool {
	area := 0.0
	for i := range v {
		a, b := c.project(v[i]), c.project(v[(i+1)%len(v)])
		area += float64(a[0]*b[1]) - float64(b[0]*a[1])
	}
	return area >= 0
}

// fill draws opaque texels, or the blended ones; it reports whether any blended texels were seen.
func (c *canvas) fill(f face) bool {
	u0, u1, v0, v1 := 1e9, -1e9, 1e9, -1e9
	s := make([][6]float64, len(f.v))
	for i := range s {
		s[i] = c.project(f.v[i])
		u0 = math.Min(u0, f.v[i][3])
		u1 = math.Max(u1, f.v[i][3])
		v0 = math.Min(v0, f.v[i][4])
		v1 = math.Max(v1, f.v[i][4])
	}
	// Stay inside the face's own texels: rounding on an edge must not pull in a neighbour.
	const tiny = 1e-6
	found := false
	tw, th := f.t.W, f.t.H
	for i := 2; i < len(s); i++ {
		a, b, cc := s[0], s[i-1], s[i]
		d := float64((b[1]-cc[1])*(a[0]-cc[0])) + float64((cc[0]-b[0])*(a[1]-cc[1]))
		if math.Abs(d) < 1e-9 {
			continue
		}
		left := javaInt(math.Max(float64(c.x0), math.Floor(math.Min(a[0], math.Min(b[0], cc[0])))))
		right := javaInt(math.Min(float64(c.x1-1), math.Ceil(math.Max(a[0], math.Max(b[0], cc[0])))))
		top := javaInt(math.Max(float64(c.y0), math.Floor(math.Min(a[1], math.Min(b[1], cc[1])))))
		bottom := javaInt(math.Min(float64(c.y1-1), math.Ceil(math.Max(a[1], math.Max(b[1], cc[1])))))
		for y := top; y <= bottom; y++ {
			for x := left; x <= right; x++ {
				px, py := float64(x)+.5-cc[0], float64(y)+.5-cc[1]
				l0 := (float64((b[1]-cc[1])*px) + float64((cc[0]-b[0])*py)) / d
				l1 := (float64((cc[1]-a[1])*px) + float64((a[0]-cc[0])*py)) / d
				l2 := 1 - l0 - l1
				if l0 < -1e-9 || l1 < -1e-9 || l2 < -1e-9 {
					continue
				}
				at := y*c.w + x
				z := float64(l0*a[3]) + float64(l1*b[3]) + float64(l2*cc[3])
				if z < c.depth[at]-1e-7 {
					continue
				}
				q := float64(l0*a[2]) + float64(l1*b[2]) + float64(l2*cc[2])
				u := clamp((float64(l0*a[4])+float64(l1*b[4])+float64(l2*cc[4]))/q, u0+tiny, math.Max(u0+tiny, u1-tiny))
				v := clamp((float64(l0*a[5])+float64(l1*b[5])+float64(l2*cc[5]))/q, v0+tiny, math.Max(v0+tiny, v1-tiny))
				texel := f.t.at(
					clampInt(javaInt(math.Floor(u*float64(tw))), 0, tw-1),
					clampInt(javaInt(math.Floor(v*float64(th))), 0, th-1))
				alpha := texel >> 24
				if alpha < 26 { // The item shaders' 0.1 alpha cutout.
					continue
				}
				if (alpha < 255) != f.blended {
					found = found || alpha < 255
					continue
				}
				k := float64(alpha) / 255
				for ch := 0; ch < 3; ch++ {
					value := float64(texel>>(16-8*ch)&255) * f.lit[ch]
					c.rgb[at*3+ch] = float32(float64(float64(c.rgb[at*3+ch])*(1-k)) + float64(value*k))
				}
				if !f.blended {
					c.depth[at] = z
				}
			}
		}
	}
	return found
}

func (c *canvas) image() *image.RGBA {
	out := image.NewRGBA(image.Rect(0, 0, c.width, c.height))
	n := float32(c.ss * c.ss)
	for y := 0; y < c.height; y++ {
		for x := 0; x < c.width; x++ {
			o := out.PixOffset(x, y)
			for ch := 0; ch < 3; ch++ {
				var sum float32
				for j := 0; j < c.ss; j++ {
					for i := 0; i < c.ss; i++ {
						sum += c.rgb[((y*c.ss+j)*c.w+x*c.ss+i)*3+ch]
					}
				}
				out.Pix[o+ch] = uint8(clampInt(javaRound(float64(sum/n)), 0, 255))
			}
			out.Pix[o+3] = 255
		}
	}
	return out
}
