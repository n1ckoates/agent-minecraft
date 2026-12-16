package saves

import (
	"bytes"
	"encoding/json"
	"errors"
	"fmt"
	"image"
	"image/png"
	"math"
	"os"
	"path/filepath"
	"sort"
	"strings"

	"github.com/n1ckoates/agent-minecraft/cli/internal/preview/assets"
	"github.com/n1ckoates/agent-minecraft/cli/internal/preview/world"
)

const (
	maxColumns = 2048
	maxSide    = 16384
	autoSide   = 4096
	colorVoid  = 0x15171c
	hatchA     = 0x3b3442
	hatchB     = 0x24202a
	paper      = 0xf4f1ea
	ink        = 0x202020
	chunkLine  = 0x2060ff
	marginLeft = 52
	marginTop  = 46
	margin     = 10
)

// Counts is a JSON object whose keys keep their order, largest count first.
type Counts []Count

// Count is one entry of Counts.
type Count struct {
	Key   string
	Value int
}

// MarshalJSON writes the counts as one object in order.
func (c Counts) MarshalJSON() ([]byte, error) {
	var b bytes.Buffer
	b.WriteByte('{')
	for i, e := range c {
		if i > 0 {
			b.WriteByte(',')
		}
		key, err := json.Marshal(e.Key)
		if err != nil {
			return nil, err
		}
		b.Write(key)
		fmt.Fprintf(&b, ":%d", e.Value)
	}
	b.WriteByte('}')
	return b.Bytes(), nil
}

type bakeFunc func(pack string, states []string) (*world.Baked, error)

// Slice draws a top-down plan of layer Y, north up: args are slice INPUT --y Y --out OUT.png
// and the options in Help. Blocks cut at Y are outlined; air shows what lies up to --depth
// below, darkened with depth. Vanilla models come from clientJar, overlaid by --pack.
func Slice(args []string, worker Worker, clientJar string, defaults map[string]string) (map[string]any, error) {
	return slice(args, worker, func(pack string, states []string) (*world.Baked, error) {
		a, err := assets.Open(clientJar, pack)
		if err != nil {
			return nil, err
		}
		defer a.Close()
		return world.Bake(a, states, defaults)
	})
}

type box struct{ x0, z0, x1, z1 int }

func (b box) width() int { return b.x1 - b.x0 + 1 }
func (b box) depth() int { return b.z1 - b.z0 + 1 }

func slice(args []string, worker Worker, bake bakeFunc) (map[string]any, error) {
	positional, opts, err := parse(args, "slice")
	if err != nil {
		return nil, err
	}
	if len(positional) != 1 {
		return nil, errors.New("slice needs INPUT --y Y --out OUT.png\n" + Help)
	}
	input, err := inputPath(positional[0])
	if err != nil {
		return nil, err
	}
	yText, hasY := opts.remove("y")
	outText, hasOut := opts.remove("out")
	if !hasY || !hasOut {
		return nil, errors.New("slice needs --y Y and --out OUT.png")
	}
	y, err := integer(yText, "--y")
	if err != nil {
		return nil, err
	}
	out, err := filepath.Abs(outText)
	if err != nil {
		return nil, err
	}
	if !strings.HasSuffix(out, ".png") {
		return nil, errors.New("Specify a .png output file")
	}
	if out == input {
		return nil, errors.New("Input and output must differ")
	}
	depthText, hasDepth := opts.remove("depth")
	depth, err := bounded(depthText, hasDepth, 8, 0, 64, "--depth")
	if err != nil {
		return nil, err
	}
	scaleText, hasScale := opts.remove("scale")
	pack := ""
	if text, ok := opts.remove("pack"); ok {
		if pack, err = inputPath(text); err != nil {
			return nil, err
		}
	}
	requested, err := requestedBox(opts)
	if err != nil {
		return nil, err
	}
	if !opts.empty() {
		return nil, errors.New("Unknown option for slice: --" + opts.keys[0])
	}

	isSave := isWorld(input)
	var b box
	if requested != nil {
		b = *requested
	} else if b, err = automatic(input, isSave, y, worker); err != nil {
		return nil, err
	}
	w, d := b.width(), b.depth()
	if w > maxColumns || d > maxColumns {
		return nil, fmt.Errorf("Slice area %dx%d is too large; narrow it with --from X,Z --to X,Z (at most %d per side)", w, d, maxColumns)
	}
	scale := min(max(autoSide/max(w, d), 1), 16)
	if hasScale {
		if scale, err = bounded(scaleText, true, 16, 1, 64, "--scale"); err != nil {
			return nil, err
		}
	}
	if w*scale > maxSide || d*scale > maxSide {
		return nil, fmt.Errorf("Image would exceed %d px; lower --scale", maxSide)
	}

	// Layer 0 is the cut at Y; layer l is l blocks below it.
	layers := depth + 1
	cells := make([]int32, layers*w*d)
	var states []string
	ids := map[string]int32{}
	coverage, err := scan(input, [6]int{b.x0, y - depth, b.z0, b.x1, y, b.z1}, worker,
		func(bx, by, bz int, state string, _ int) error {
			id, ok := ids[state]
			if !ok {
				states = append(states, state)
				id = int32(len(states))
				ids[state] = id
			}
			cells[((y-by)*d+(bz-b.z0))*w+bx-b.x0] = id
			return nil
		})
	if err != nil {
		return nil, err
	}
	absentColumns := make([]bool, w*d)
	partial := map[string]int{}
	absentChunks := 0
	if coverage.world {
		for cz := b.z0 >> 4; cz <= b.z1>>4; cz++ {
			for cx := b.x0 >> 4; cx <= b.x1>>4; cx++ {
				if status, ok := coverage.chunks[[2]int{cx, cz}]; ok {
					if status != "" && status != "minecraft:full" {
						partial[status]++
					}
					continue
				}
				absentChunks++
				for z := max(b.z0, cz*16); z <= min(b.z1, cz*16+15); z++ {
					for x := max(b.x0, cx*16); x <= min(b.x1, cx*16+15); x++ {
						absentColumns[(z-b.z0)*w+x-b.x0] = true
					}
				}
			}
		}
	} else if size := coverage.size; size != nil {
		for z := b.z0; z <= b.z1; z++ {
			for x := b.x0; x <= b.x1; x++ {
				absentColumns[(z-b.z0)*w+x-b.x0] = x < 0 || z < 0 || x >= size[0] || z >= size[2] || y < 0 || y >= size[1]
			}
		}
	}

	baked, err := bake(pack, append([]string{}, states...))
	if err != nil {
		return nil, err
	}
	byID := make([]*world.State, len(states)+1)
	for i, name := range states {
		if s, ok := baked.States[name]; ok {
			byID[i+1] = &s
		}
	}

	p := &plan{baked: baked, states: byID, cells: cells, absent: absentColumns, box: b, y: y,
		layers: layers, scale: scale, w: w, d: d}
	img := p.draw(depth)
	if err := os.MkdirAll(filepath.Dir(out), 0o755); err != nil {
		return nil, err
	}
	var encoded bytes.Buffer
	if err := png.Encode(&encoded, img); err != nil {
		return nil, err
	}
	if err := os.WriteFile(out, encoded.Bytes(), 0o644); err != nil {
		return nil, err
	}

	coordinates := "export-local"
	if isSave {
		coordinates = "absolute"
	}
	result := map[string]any{
		"command": "slice",
		"input":   input,
		"output":  out,
		"width":   img.Bounds().Dx(),
		"height":  img.Bounds().Dy(),
		"y":       y,
		"depth":   depth,
		"scale":   scale,
		"bounds": map[string]any{
			"from": fmt.Sprintf("%d,%d", b.x0, b.z0),
			"to":   fmt.Sprintf("%d,%d", b.x1, b.z1),
		},
		"plot":        fmt.Sprintf("north up, east right; plot origin at %d,%d px", marginLeft, marginTop),
		"coordinates": coordinates,
		"states":      len(states),
		"columns": map[string]any{
			"cut": p.cut, "below": p.below, "empty": p.empty, "absent": p.missing,
		},
		"layer": p.layerCounts(states, 12),
	}
	if coverage.world {
		result["absentChunks"] = absentChunks
	}
	if len(partial) > 0 {
		chunks := map[string]any{}
		for k, v := range partial {
			chunks[k] = v
		}
		result["partialChunks"] = chunks
	}
	return result, nil
}

func requestedBox(opts *options) (*box, error) {
	from, hasFrom := opts.remove("from")
	to, hasTo := opts.remove("to")
	center, hasCenter := opts.remove("center")
	radius, hasRadius := opts.remove("radius")
	if hasFrom || hasTo {
		if !hasFrom || !hasTo || hasCenter || hasRadius {
			return nil, errors.New("Use --from X,Z with --to X,Z, or --center with --radius")
		}
		a, err := pair(from, "--from")
		if err != nil {
			return nil, err
		}
		b, err := pair(to, "--to")
		if err != nil {
			return nil, err
		}
		return &box{min(a[0], b[0]), min(a[1], b[1]), max(a[0], b[0]), max(a[1], b[1])}, nil
	}
	if hasCenter || hasRadius {
		if !hasCenter || !hasRadius {
			return nil, errors.New("--center X,Z needs --radius R")
		}
		c, err := pair(center, "--center")
		if err != nil {
			return nil, err
		}
		r, err := bounded(radius, true, 0, 0, maxColumns/2-1, "--radius")
		if err != nil {
			return nil, err
		}
		return &box{c[0] - r, c[1] - r, c[0] + r, c[1] + r}, nil
	}
	return nil, nil
}

// automatic finds the blocks at the cut, padded by two; for exports with a stored size, that
// extent.
func automatic(input string, isSave bool, y int, worker Worker) (box, error) {
	var c coverage
	var err error
	if isSave {
		r, err := regions(input)
		if err != nil {
			return box{}, err
		}
		if r == nil {
			return box{}, errors.New("No region files in " + input)
		}
		c, err = scan(input, [6]int{r[0] * 512, y, r[1] * 512, r[2]*512 + 511, y, r[3]*512 + 511}, worker, nil)
		if err != nil {
			return box{}, err
		}
	} else {
		c, err = scan(input, [6]int{math.MinInt32 / 2, y, math.MinInt32 / 2, math.MaxInt32 / 2, y, math.MaxInt32 / 2}, worker, nil)
		if err != nil {
			return box{}, err
		}
		if c.size != nil {
			return box{0, 0, c.size[0] - 1, c.size[2] - 1}, nil
		}
	}
	if c.extent == nil {
		return box{}, fmt.Errorf("No blocks at Y=%d; pass --from X,Z --to X,Z to plot an area anyway", y)
	}
	pad := 1
	if isSave {
		pad = 2
	}
	e := c.extent
	return box{e[0] - pad, e[1] - pad, e[2] + pad, e[3] + pad}, nil
}

// plan is a fullbright orthographic view from above, cut at the top layer.
type plan struct {
	baked                      *world.Baked
	states                     []*world.State
	cells                      []int32
	absent                     []bool
	box                        box
	y, layers, scale, w, d     int
	cut, below, empty, missing int
	hits                       []hit
}

type hit struct {
	height, r, g, b, a float32
}

func (p *plan) draw(depth int) *image.RGBA {
	pw, ph := p.w*p.scale, p.d*p.scale
	pixels := make([]int, pw*ph)
	layer := make([]int8, pw*ph) // -1 absent, -2 nothing within depth
	var colour [3]float32
	for cz := 0; cz < p.d; cz++ {
		for cx := 0; cx < p.w; cx++ {
			column, top := cz*p.w+cx, math.MaxInt
			for sz := 0; sz < p.scale; sz++ {
				for sx := 0; sx < p.scale; sx++ {
					px, pz := cx*p.scale+sx, cz*p.scale+sz
					at := pz*pw + px
					if p.absent[column] {
						if (px+pz)/max(2, p.scale/4)%2 == 0 {
							pixels[at] = hatchA
						} else {
							pixels[at] = hatchB
						}
						layer[at] = -1
						continue
					}
					found := p.trace(cx, cz, (float32(sx)+.5)/float32(p.scale), (float32(sz)+.5)/float32(p.scale), &colour)
					if found < 0 {
						layer[at] = -2
						pixels[at] = colorVoid
						continue
					}
					layer[at] = int8(found)
					top = min(top, found)
					f := float32(1)
					if found > 0 {
						f = max(.35, .66-.05*float32(found-1))
					}
					pixels[at] = rgb(colour[0]*f, colour[1]*f, colour[2]*f)
				}
			}
			switch {
			case p.absent[column]:
				p.missing++
			case top == 0:
				p.cut++
			case top != math.MaxInt:
				p.below++
			default:
				p.empty++
			}
		}
	}
	// Outline whatever the cut passes through, as on an architectural plan.
	line := max(1, p.scale/10)
	shaded := append([]int{}, pixels...)
	for pz := 0; pz < ph; pz++ {
		for px := 0; px < pw; px++ {
			at := pz*pw + px
			if layer[at] != 0 {
				continue
			}
			edge := false
			for k := 1; k <= line && !edge; k++ {
				edge = px >= k && layer[at-k] != 0 ||
					px+k < pw && layer[at+k] != 0 ||
					pz >= k && layer[at-k*pw] != 0 ||
					pz+k < ph && layer[at+k*pw] != 0
			}
			if edge {
				shaded[at] = mix(pixels[at], 0x0c0c0c, .85)
			}
		}
	}
	pixels = shaded
	if p.scale >= 6 {
		for pz := 0; pz < ph; pz++ {
			for px := 0; px < pw; px++ {
				wx, wz := p.box.x0+px/p.scale, p.box.z0+pz/p.scale
				bx, bz := px%p.scale == 0, pz%p.scale == 0
				if bx && wx&15 == 0 || bz && wz&15 == 0 {
					pixels[pz*pw+px] = mix(pixels[pz*pw+px], chunkLine, .45)
				} else if bx || bz {
					pixels[pz*pw+px] = mix(pixels[pz*pw+px], 0, .16)
				}
			}
		}
	}
	return p.frame(pixels, pw, ph, depth)
}

// trace composites the surfaces a downward ray meets in one column and returns the first layer
// hit, or -1.
func (p *plan) trace(cx, cz int, u, v float32, out *[3]float32) int {
	var r, g, b, alpha float32
	first := -1
	for l := 0; l < p.layers && alpha < .99; l++ {
		id := p.cells[(l*p.d+cz)*p.w+cx]
		if id == 0 || p.states[id] == nil {
			continue
		}
		wx, wy, wz := p.box.x0+cx, p.y-l, p.box.z0+cz
		p.hits = p.hits[:0]
		for _, part := range p.states[id].Parts {
			model := world.Pick(part, wx, wy, wz)
			for i := range p.baked.Models[model] {
				p.hitQuad(&p.baked.Models[model][i], u, v)
			}
		}
		if len(p.hits) == 0 {
			continue
		}
		sort.SliceStable(p.hits, func(i, j int) bool { return p.hits[i].height > p.hits[j].height })
		for _, h := range p.hits {
			a := h.a * (1 - alpha)
			r += h.r * a
			g += h.g * a
			b += h.b * a
			alpha += a
			if first < 0 {
				first = l
			}
			if alpha >= .99 {
				break
			}
		}
	}
	if first < 0 {
		return -1
	}
	// Let the void show through what remains transparent.
	rest := 1 - alpha
	out[0] = r + rest*float32(colorVoid>>16&255)/255
	out[1] = g + rest*float32(colorVoid>>8&255)/255
	out[2] = b + rest*float32(colorVoid&255)/255
	return first
}

// hitQuad records where a downward ray at (u, v) in the block meets q: height, colour and alpha.
func (p *plan) hitQuad(q *world.Quad, u, v float32) {
	n, o, eu, ev := q.N, q.P, q.EU, q.EV
	if n.Y <= 1e-4 {
		return
	}
	height := o.Y - (n.X*(u-o.X)+n.Z*(v-o.Z))/n.Y
	x, yy, z := u-o.X, height-o.Y, v-o.Z
	a := (x*eu.X + yy*eu.Y + z*eu.Z) / eu.Dot(eu)
	if !(a >= 0 && a <= 1) {
		return
	}
	c := (x*ev.X + yy*ev.Y + z*ev.Z) / ev.Dot(ev)
	if !(c >= 0 && c <= 1) {
		return
	}
	t := &p.baked.Textures[q.Tex]
	tu, tv := q.U+a*q.UU+c*q.VU, q.V+a*q.UV+c*q.VV
	texel := (texelIndex(tv, t.H)*t.W + texelIndex(tu, t.W)) * 4
	alpha := t.RGBA[texel+3]
	if alpha < 26 {
		return
	}
	shade := max(q.Shade, .75)
	opacity := float32(1)
	if t.Partial {
		opacity = float32(alpha) / 255
	}
	p.hits = append(p.hits, hit{
		height,
		float32(t.RGBA[texel]) / 255 * q.Tint.X * shade,
		float32(t.RGBA[texel+1]) / 255 * q.Tint.Y * shade,
		float32(t.RGBA[texel+2]) / 255 * q.Tint.Z * shade,
		opacity,
	})
}

// texelIndex is floor(t * size) clamped to the texture.
func texelIndex(t float32, size int) int {
	f := math.Floor(float64(t * float32(size)))
	if !(f >= 0) {
		return 0
	}
	if f > float64(size-1) {
		return size - 1
	}
	return int(f)
}

func (p *plan) frame(plot []int, pw, ph, depth int) *image.RGBA {
	type entry struct {
		colour int // -1 for the outlined cut
		label  string
	}
	legend := []entry{
		{-1, fmt.Sprintf("cut at Y %d (outlined)", p.y)},
		{colorVoid, fmt.Sprintf("nothing within %d below", depth)},
		{hatchA, "not stored / outside input"},
	}
	if p.scale >= 6 {
		legend = append(legend, entry{chunkLine, "chunk border"})
	}
	width := max(marginLeft+pw+margin, 380)
	// Wrap the legend to the plot's width.
	places := make([][2]int, len(legend))
	for i, lx, row := 0, marginLeft, 0; i < len(legend); i++ {
		itemWidth := 16 + textWidth(legend[i].label) + 14
		if lx > marginLeft && lx+itemWidth > width-margin {
			lx = marginLeft
			row++
		}
		places[i] = [2]int{lx, row}
		lx += itemWidth
	}
	rows := places[len(places)-1][1] + 1
	height := marginTop + ph + margin + rows*17 + 4
	c := &canvas{image.NewRGBA(image.Rect(0, 0, width, height))}
	c.fill(0, 0, width, height, paper)
	for z := 0; z < ph; z++ {
		for x := 0; x < pw; x++ {
			c.set(marginLeft+x, marginTop+z, plot[z*pw+x])
		}
	}
	b := p.box
	c.text(fmt.Sprintf("Y %d   X %d…%d   Z %d…%d   N ↑", p.y, b.x0, b.x1, b.z0, b.z1), 6, 16, ink, true)
	step := 1
	for step*p.scale < max(textWidth("-0000")+6, 18) {
		step *= 2
	}
	for x := ceilDiv(b.x0, step) * step; x <= b.x1; x += step {
		s := fmt.Sprint(x)
		cxp := marginLeft + (x-b.x0)*p.scale + p.scale/2
		c.text(s, cxp-textWidth(s)/2, marginTop-7, ink, false)
		c.fill(cxp, marginTop-4, 1, 4, ink)
	}
	zstep := 1
	for zstep*p.scale < lineHeight+2 {
		zstep *= 2
	}
	for z := ceilDiv(b.z0, zstep) * zstep; z <= b.z1; z += zstep {
		s := fmt.Sprint(z)
		czp := marginTop + (z-b.z0)*p.scale + p.scale/2
		c.text(s, marginLeft-6-textWidth(s), czp+glyphAscent/2-1, ink, false)
		c.fill(marginLeft-4, czp, 4, 1, ink)
	}
	c.text("x →", marginLeft+pw-textWidth("x →"), 30, ink, false)
	c.text("z ↓", 6, 30, ink, false)
	for i, e := range legend {
		x, y := places[i][0], marginTop+ph+margin+places[i][1]*17
		if e.colour < 0 {
			c.outline(x, y, 12, 12, 0x101010)
			c.outline(x+1, y+1, 10, 10, 0x101010)
		} else {
			c.fill(x, y, 12, 12, e.colour)
		}
		c.text(e.label, x+16, y+10, ink, false)
	}
	return c.img
}

func (p *plan) layerCounts(names []string, limit int) Counts {
	counts := map[string]int{}
	for i := 0; i < p.w*p.d; i++ {
		if p.cells[i] != 0 {
			counts[names[p.cells[i]-1]]++
		}
	}
	out := make(Counts, 0, len(counts))
	for k, v := range counts {
		out = append(out, Count{k, v})
	}
	sort.Slice(out, func(i, j int) bool {
		if out[i].Value != out[j].Value {
			return out[i].Value > out[j].Value
		}
		return out[i].Key < out[j].Key
	})
	if len(out) > limit {
		out = out[:limit]
	}
	return out
}

// ---------------------------------------------------------------- values

// round matches Java's Math.round for floats.
func round(f float32) int {
	if f != f {
		return 0
	}
	return int(math.Floor(float64(f) + .5))
}

func rgb(r, g, b float32) int {
	return round(clamp01(r)*255)<<16 | round(clamp01(g)*255)<<8 | round(clamp01(b)*255)
}

func clamp01(f float32) float32 { return min(max(f, 0), 1) }

func mix(a, b int, t float32) int {
	channel := func(shift int) int {
		return round(float32(a>>shift&255)*(1-t) + float32(b>>shift&255)*t)
	}
	return channel(16)<<16 | channel(8)<<8 | channel(0)
}

// ceilDiv rounds a / b up for positive b, as Java's Math.ceilDiv does.
func ceilDiv(a, b int) int {
	q := a / b
	if a%b != 0 && a > 0 {
		q++
	}
	return q
}
