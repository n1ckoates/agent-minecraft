package world

import (
	"bufio"
	"bytes"
	"errors"
	"fmt"
	"io"
	"math"
	"os"
	"slices"
	"unicode"
	"unicode/utf8"
)

// Quad float fields: origin, two edges, normal, squared edge lengths, texture origin and steps,
// tint, shade. Quad int fields follow them in their own array.
const (
	qf     = 24
	qi     = 6
	fP     = 0
	fEU    = 3
	fEV    = 6
	fN     = 9
	fLU    = 12
	fLV    = 13
	fUV    = 14
	fTint  = 20
	fShade = 23

	iTex    = 0
	iCull   = 1
	iGlow   = 2
	iAO     = 3
	iFluid  = 4
	iFacing = 5

	sectionSize = 16 * 16 * 16
	maxSections = 1 << 23
)

var (
	stepX = [6]int{0, 0, 0, 0, -1, 1}
	stepY = [6]int{-1, 1, 0, 0, 0, 0}
	stepZ = [6]int{0, 0, -1, 1, 0, 0}
)

type (
	cellSection  = [sectionSize]uint16 // state index + 1, or 0
	lightSection = [sectionSize]byte
	refSection   = [sectionSize + 1]int32
)

// Untouched sections share these, and set copies them before the first write.
var darkSection, skySection = new(lightSection), func() *lightSection {
	s := new(lightSection)
	for i := range s {
		s[i] = 15
	}
	return s
}()

// Log receives the progress lines the Java renderer printed to standard error.
var Log io.Writer = os.Stderr

// Scene is a loaded box of blocks with its light, in coordinates relative to the box corner.
// Cells outside it are open sky. Storage is split into 16-block sections and untouched ones share
// arrays, so a sparse or tall box stays cheap. A scene is read-only once loaded and can be
// rendered by several goroutines at once.
type Scene struct {
	// Baked geometry, flattened so that tracing allocates nothing.
	quadF      []float32
	quadI      []int32
	modelStart []int32
	bounds     []float32 // low then high corner per model
	texels     [][]byte
	texW, texH []int32
	partial    []bool

	states                []State
	stateName, stateFluid []int32
	opaque, same          []bool
	leaves, enters        []int32 // faces that stop light going out of and into a state

	ox, oy, oz, nx, ny, nz int
	sx, sy, sz             int
	cells                  []*cellSection
	sky, block             []*lightSection
	refStart               []*refSection // per section, nil when nothing is drawn there
	refs                   []int32       // model, x, y, z

	blockCount int
	blocks     []int32 // x, y, z, state, light

	refCursor []*refSection
	props     []Prop
}

// Load reads the blocks within view.Distance of the eye from tsv, a file of lines holding x, y, z,
// block state and exported light 0..15 separated by tabs, and floods it with sky and block light.
// Props are entity models from the entity baker, drawn in place but left out of the light flood.
// The scene serves other views only with the same eye and distance.
func Load(baked *Baked, tsv string, view View, props []Prop) (*Scene, error) {
	if baked == nil {
		return nil, errors.New("no baked models")
	}
	if err := Check(view); err != nil {
		return nil, err
	}
	s := &Scene{}
	// Like blocks, entities beyond --distance are left out, so a read shared by several views stays per view.
	for _, p := range props {
		dx, dz := float64(p.X)+.5-view.X, float64(p.Z)+.5-view.Z
		if math.Sqrt(float64(dx*dx)+float64(dz*dz)) <= view.Distance+1 && math.Abs(float64(p.Y)+.5-view.Y) <= view.Distance+1 {
			if p.Model < 0 || p.Model >= len(baked.Models) {
				return nil, fmt.Errorf("an entity uses missing model %d", p.Model)
			}
			s.props = append(s.props, p)
		}
	}
	if err := s.flatten(baked); err != nil {
		return nil, err
	}
	if err := s.read(baked, tsv, view); err != nil {
		return nil, err
	}
	if err := s.placeModels(); err != nil {
		return nil, err
	}
	s.light()
	s.blocks = nil
	return s, nil
}

func (s *Scene) inside(x, y, z int) bool {
	return x >= 0 && y >= 0 && z >= 0 && x < s.nx && y < s.ny && z < s.nz
}

func (s *Scene) section(x, y, z int) int { return ((y>>4)*s.sz+(z>>4))*s.sx + (x >> 4) }

func local(x, y, z int) int { return (y&15)<<8 | (z&15)<<4 | x&15 }

// cell returns the state index in a cell of the box, or -1.
func (s *Scene) cell(x, y, z int) int {
	c := s.cells[s.section(x, y, z)]
	if c == nil {
		return -1
	}
	return int(c[local(x, y, z)]) - 1
}

// sample returns block light in bits 0..3, sky light in bits 4..7, and bit 8 when the cell holds
// an opaque block.
func (s *Scene) sample(x, y, z int) int {
	if !s.inside(x, y, z) {
		return 15 << 4
	}
	n, i := s.section(x, y, z), local(x, y, z)
	state := 0
	if c := s.cells[n]; c != nil {
		state = int(c[i])
	}
	v := int(s.block[n][i]) | int(s.sky[n][i])<<4
	if state != 0 && s.opaque[state-1] {
		v |= 256
	}
	return v
}

func (s *Scene) flatten(baked *Baked) error {
	count := len(baked.Textures)
	s.texels, s.texW, s.texH, s.partial = make([][]byte, count), make([]int32, count), make([]int32, count), make([]bool, count)
	for i, t := range baked.Textures {
		s.texels[i], s.texW[i], s.texH[i], s.partial[i] = t.RGBA, int32(t.W), int32(t.H), t.Partial
	}
	models := baked.Models
	s.modelStart = make([]int32, len(models)+1)
	total := 0
	for m, model := range models {
		total += len(model)
		if total > math.MaxInt32/qf {
			return errors.New("too many baked quads")
		}
		s.modelStart[m+1] = int32(total)
	}
	s.quadF, s.quadI, s.bounds = make([]float32, total*qf), make([]int32, total*qi), make([]float32, len(models)*6)
	used := make([]bool, count)
	q := 0
	for m, model := range models {
		b := s.bounds[m*6 : m*6+6]
		b[0], b[1], b[2], b[3], b[4], b[5] = 1e9, 1e9, 1e9, -1e9, -1e9, -1e9
		for _, quad := range model {
			if quad.Tex < 0 || quad.Tex >= count {
				return fmt.Errorf("model %d uses missing texture %d", m, quad.Tex)
			}
			if quad.Cull > 5 {
				return fmt.Errorf("model %d has a face culled toward unknown side %d", m, quad.Cull)
			}
			used[quad.Tex] = true
			f, i := s.quadF[q*qf:q*qf+qf], s.quadI[q*qi:q*qi+qi]
			q++
			put(f[fP:], quad.P)
			put(f[fEU:], quad.EU)
			put(f[fEV:], quad.EV)
			put(f[fN:], quad.N)
			f[fLU], f[fLV] = quad.EU.Dot(quad.EU), quad.EV.Dot(quad.EV)
			f[fUV], f[fUV+1], f[fUV+2], f[fUV+3], f[fUV+4], f[fUV+5] = quad.U, quad.V, quad.UU, quad.UV, quad.VU, quad.VV
			put(f[fTint:], quad.Tint)
			f[fShade] = quad.Shade
			i[iTex], i[iCull], i[iGlow] = int32(quad.Tex), int32(quad.Cull), int32(quad.Glow)
			i[iAO], i[iFluid], i[iFacing] = int32(quad.AO), int32(quad.Fluid), int32(quad.Facing)
			a, c := quad.P.Add(quad.EU), quad.P.Add(quad.EV)
			for _, corner := range [4]V{quad.P, a, c, a.Add(quad.EV)} {
				for k := 0; k < 3; k++ {
					b[k] = min(b[k], corner.At(k))
					b[3+k] = max(b[3+k], corner.At(k))
				}
			}
		}
	}
	for i, t := range baked.Textures {
		if used[i] && (t.W < 1 || t.H < 1 || t.W > math.MaxInt32/4/t.H || len(t.RGBA) < t.W*t.H*4) {
			return fmt.Errorf("texture %d holds no %d by %d RGBA picture", i, t.W, t.H)
		}
	}
	return nil
}

func put(f []float32, v V) { f[0], f[1], f[2] = v.X, v.Y, v.Z }

func (s *Scene) model(m int) bool { return m >= 0 && m < len(s.modelStart)-1 }

func (s *Scene) read(baked *Baked, tsv string, view View) error {
	count := len(baked.States)
	if count >= math.MaxUint16 {
		return fmt.Errorf("too many block states: %d", count)
	}
	keys := make([]string, 0, count)
	for k := range baked.States {
		keys = append(keys, k)
	}
	slices.Sort(keys)
	s.states, s.stateName, s.stateFluid = make([]State, count), make([]int32, count), make([]int32, count)
	s.opaque, s.same, s.leaves, s.enters = make([]bool, count), make([]bool, count), make([]int32, count), make([]int32, count)
	ids := make(map[string]int32, count)
	for i, k := range keys {
		st := baked.States[k]
		for _, part := range st.Parts {
			for _, c := range part {
				if !s.model(c.Model) {
					return fmt.Errorf("%s uses missing model %d", k, c.Model)
				}
			}
		}
		if st.Fluid != 0 && (!s.model(st.Open) || !s.model(st.Full)) {
			return fmt.Errorf("%s has no fluid models", k)
		}
		ids[k] = int32(i)
		s.states[i], s.stateName[i], s.stateFluid[i] = st, int32(st.Name), int32(st.Fluid)
		s.opaque[i], s.same[i] = st.Opaque != 0, st.Same != 0
		s.enters[i], s.leaves[i] = int32(st.Block), int32(st.Block)
		if s.opaque[i] && st.Emit != 0 {
			s.leaves[i] = 0
		}
	}

	loX, loY, loZ := math.MaxInt32, math.MaxInt32, math.MaxInt32
	hiX, hiY, hiZ := math.MinInt32, math.MinInt32, math.MinInt32
	var beyond, number int64
	file, err := os.Open(tsv)
	if err != nil {
		return err
	}
	defer file.Close()
	lines := bufio.NewScanner(file)
	lines.Buffer(make([]byte, 0, 1<<16), math.MaxInt32)
	lines.Split(splitLines)
	s.blocks = make([]int32, 0, 5<<12)
	for lines.Scan() {
		number++
		line := lines.Bytes()
		if !utf8.Valid(line) {
			return fmt.Errorf("%s:%d: the line is not UTF-8", tsv, number)
		}
		if blank(line) {
			continue
		}
		x, y, z, name, light, ok := parseLine(line)
		if !ok {
			return fmt.Errorf("%s:%d: expected x, y, z, block state, light 0..15, separated by tabs", tsv, number)
		}
		dx, dy, dz := float64(x)+.5-view.X, float64(y)+.5-view.Y, float64(z)+.5-view.Z
		if math.Sqrt(float64(dx*dx)+float64(dz*dz)) > view.Distance || math.Abs(dy) > view.Distance {
			beyond++
			continue
		}
		state, known := ids[string(name)]
		if !known {
			return fmt.Errorf("%s:%d: no baked model for %s", tsv, number, name)
		}
		if len(s.blocks) > math.MaxInt32-5 {
			return errors.New("too many blocks within --distance of the camera")
		}
		s.blocks = append(s.blocks, x, y, z, state, light)
		s.blockCount++
		loX, loY, loZ = min(loX, int(x)), min(loY, int(y)), min(loZ, int(z))
		hiX, hiY, hiZ = max(hiX, int(x)), max(hiY, int(y)), max(hiZ, int(z))
	}
	if err := lines.Err(); err != nil {
		return fmt.Errorf("%s: %w", tsv, err)
	}
	if s.blockCount == 0 && len(s.props) == 0 {
		return errors.New("no blocks within --distance of the camera; check the eye coordinates")
	}
	for _, p := range s.props { // the box grows to hold every cell an entity model reaches
		m := p.Model
		if s.modelStart[m] == s.modelStart[m+1] {
			continue
		}
		b := s.bounds[m*6 : m*6+6]
		loX, hiX = min(loX, low(p.X, b[0])), max(hiX, high(p.X, b[3]))
		loY, hiY = min(loY, low(p.Y, b[1])), max(hiY, high(p.Y, b[4]))
		loZ, hiZ = min(loZ, low(p.Z, b[2])), max(hiZ, high(p.Z, b[5]))
	}
	if loX > hiX {
		return errors.New("nothing to draw within --distance of the camera")
	}
	s.ox, s.oy, s.oz = loX-3, loY-3, loZ-3
	wide, tall, deep := int64(hiX)-int64(s.ox)+4, int64(hiY)-int64(s.oy)+4, int64(hiZ)-int64(s.oz)+4
	if max(wide, tall, deep) > 1<<20 || ((wide+15)>>4)*((tall+15)>>4)*((deep+15)>>4) > maxSections {
		return fmt.Errorf("the loaded box is too large (%d x %d x %d); lower --distance", wide, tall, deep)
	}
	s.nx, s.ny, s.nz = int(wide), int(tall), int(deep)
	s.sx, s.sy, s.sz = (s.nx+15)>>4, (s.ny+15)>>4, (s.nz+15)>>4
	s.cells = make([]*cellSection, s.sx*s.sy*s.sz)
	for at := 0; at < len(s.blocks); at += 5 {
		b := s.blocks[at : at+5]
		b[0] -= int32(s.ox)
		b[1] -= int32(s.oy)
		b[2] -= int32(s.oz)
		x, y, z := int(b[0]), int(b[1]), int(b[2])
		n := s.section(x, y, z)
		if s.cells[n] == nil {
			s.cells[n] = new(cellSection)
		}
		s.cells[n][local(x, y, z)] = uint16(b[3] + 1)
	}
	fmt.Fprintf(Log, "preview: %d blocks in range, %d beyond --distance, box %d %d %d to %d %d %d\n",
		s.blockCount, beyond, loX, loY, loZ, hiX, hiY, hiZ)
	return nil
}

// splitLines ends a line at \n, \r or \r\n, like Java's BufferedReader.readLine.
func splitLines(data []byte, atEOF bool) (int, []byte, error) {
	if i := bytes.IndexAny(data, "\r\n"); i >= 0 {
		if data[i] == '\n' {
			return i + 1, data[:i], nil
		}
		if i+1 < len(data) {
			if data[i+1] == '\n' {
				return i + 2, data[:i], nil
			}
			return i + 1, data[:i], nil
		}
		if atEOF {
			return i + 1, data[:i], nil
		}
		return 0, nil, nil
	}
	if atEOF && len(data) > 0 {
		return len(data), data, nil
	}
	return 0, nil, nil
}

// blank follows Java's String.isBlank, which counts Character.isWhitespace code points.
func blank(line []byte) bool {
	for _, r := range string(line) {
		switch {
		case r == '\t' || r == '\n' || r == '\v' || r == '\f' || r == '\r' || r >= 0x1C && r <= 0x1F:
		case r == 0xA0 || r == 0x2007 || r == 0x202F:
			return false
		case unicode.In(r, unicode.Zs, unicode.Zl, unicode.Zp):
		default:
			return false
		}
	}
	return true
}

// parseLine accepts exactly five tab-separated fields with decimal int32 coordinates.
func parseLine(line []byte) (x, y, z int32, name []byte, light int32, ok bool) {
	var fields [5][]byte
	for i := 0; i < 4; i++ {
		tab := bytes.IndexByte(line, '\t')
		if tab < 0 {
			return
		}
		fields[i], line = line[:tab], line[tab+1:]
	}
	fields[4] = line
	var okX, okY, okZ, okLight bool
	x, okX = parseInt(fields[0])
	y, okY = parseInt(fields[1])
	z, okZ = parseInt(fields[2])
	light, okLight = parseInt(fields[4])
	name = fields[3]
	ok = okX && okY && okZ && okLight && len(name) > 0 && light >= 0 && light <= 15
	return
}

// parseInt reads an optional sign and ASCII decimal digits that fit an int32.
func parseInt(b []byte) (int32, bool) {
	negative := len(b) > 0 && b[0] == '-'
	if len(b) > 0 && (b[0] == '-' || b[0] == '+') {
		b = b[1:]
	}
	if len(b) == 0 {
		return 0, false
	}
	limit := int64(math.MaxInt32)
	if negative {
		limit++
	}
	var v int64
	for _, c := range b {
		if c < '0' || c > '9' {
			return 0, false
		}
		if v = v*10 + int64(c-'0'); v > limit {
			return 0, false
		}
	}
	if negative {
		v = -v
	}
	return int32(v), true
}

// pick follows the client's own position hash, so randomly turned blocks match what a player sees.
func pick(part []Choice, x, y, z int32) int {
	if len(part) == 1 {
		return part[0].Model
	}
	var total int32
	for _, c := range part {
		total += int32(c.Weight)
	}
	l := int64(x*3129871) ^ int64(z)*116129781 ^ int64(y)
	l = (l*l*42317861 + l*11) >> 16
	const mask = 1<<48 - 1
	seed := (l ^ 0x5DEECE66D) & mask
	seed = (seed*0x5DEECE66D + 11) & mask
	bits := int32(uint64(seed) >> 17)
	var n int32
	if total&(total-1) == 0 {
		n = int32(int64(total) * int64(bits) >> 31)
	} else {
		n = bits % total
	}
	for _, c := range part {
		if n -= int32(c.Weight); n < 0 {
			return c.Model
		}
	}
	return part[0].Model
}

// placeModels lists each model in every cell it touches, since models may poke out of their own
// cell (banners, signs).
func (s *Scene) placeModels() error {
	s.refStart = make([]*refSection, len(s.cells))
	s.placeAll(false)
	total := int64(0)
	s.refCursor = make([]*refSection, len(s.cells))
	for n, start := range s.refStart {
		if start == nil {
			continue
		}
		for i := range start {
			total += int64(start[i])
			if total > math.MaxInt32/4 {
				return errors.New("too many model placements in the loaded box; lower --distance")
			}
			start[i] = int32(total)
		}
		cursor := *start
		s.refCursor[n] = &cursor
	}
	s.refs = make([]int32, total*4)
	s.placeAll(true)
	s.refCursor = nil
	return nil
}

func (s *Scene) placeAll(fill bool) {
	for at := 0; at < len(s.blocks); at += 5 {
		x, y, z := int(s.blocks[at]), int(s.blocks[at+1]), int(s.blocks[at+2])
		st := &s.states[s.blocks[at+3]]
		for _, part := range st.Parts {
			if len(part) != 0 {
				s.place(pick(part, int32(x+s.ox), int32(y+s.oy), int32(z+s.oz)), x, y, z, fill)
			}
		}
		if st.Fluid != 0 {
			above, m := s.cell(x, y+1, z), st.Open
			if above >= 0 && int(s.stateFluid[above]) == st.Fluid {
				m = st.Full
			}
			s.place(m, x, y, z, fill)
		}
	}
	for _, p := range s.props {
		s.place(p.Model, p.X-s.ox, p.Y-s.oy, p.Z-s.oz, fill)
	}
}

func (s *Scene) place(m, x, y, z int, fill bool) {
	if s.modelStart[m] == s.modelStart[m+1] {
		return
	}
	b := s.bounds[m*6 : m*6+6]
	x0, y0, z0 := low(x, b[0]), low(y, b[1]), low(z, b[2])
	x1, y1, z1 := high(x, b[3]), high(y, b[4]), high(z, b[5])
	for cy := y0; cy <= y1; cy++ {
		for cz := z0; cz <= z1; cz++ {
			for cx := x0; cx <= x1; cx++ {
				if !s.inside(cx, cy, cz) {
					continue
				}
				n, i := s.section(cx, cy, cz), local(cx, cy, cz)
				if !fill {
					if s.refStart[n] == nil {
						s.refStart[n] = new(refSection)
					}
					s.refStart[n][i+1]++
					continue
				}
				to := s.refCursor[n][i] * 4
				s.refCursor[n][i]++
				s.refs[to], s.refs[to+1], s.refs[to+2], s.refs[to+3] = int32(m), int32(x), int32(y), int32(z)
			}
		}
	}
}

func low(cell int, edge float32) int {
	return javaInt(math.Floor(float64(float32(cell) + edge + 1e-3)))
}

func high(cell int, edge float32) int {
	return max(cell, javaInt(math.Ceil(float64(float32(cell)+edge-1e-3)))-1)
}

// javaInt converts like Java's (int) cast of a double: NaN is 0 and large values saturate.
func javaInt(v float64) int {
	switch {
	case v != v:
		return 0
	case v >= math.MaxInt32:
		return math.MaxInt32
	case v <= math.MinInt32:
		return math.MinInt32
	}
	return int(v)
}

// blocked reports whether a step is stopped by an opaque block or by a slab or stair side that
// fills the shared face.
func (s *Scene) blocked(from, to, d int) bool {
	return from >= 0 && (s.leaves[from]>>d)&1 != 0 || to >= 0 && (s.enters[to]>>(d^1))&1 != 0
}

func (s *Scene) light() {
	s.sky, s.block = make([]*lightSection, len(s.cells)), make([]*lightSection, len(s.cells))
	for i := range s.sky {
		s.sky[i], s.block[i] = darkSection, darkSection
	}
	for z := 0; z < s.sz; z++ {
		for x := 0; x < s.sx; x++ {
			s.skyColumn(x, z)
		}
	}
	queue := newQueue()
	s.seedSky(queue)
	s.flood(s.sky, queue)
	for at := 0; at < len(s.blocks); at += 5 {
		emit := s.states[s.blocks[at+3]].Emit
		if emit == 0 {
			continue
		}
		x, y, z := int(s.blocks[at]), int(s.blocks[at+1]), int(s.blocks[at+2])
		s.set(s.block, x, y, z, emit)
		queue.add(x, y, z)
	}
	s.flood(s.block, queue)
	// Exported light only adds what the visible blocks don't explain, such as a lamp outside the
	// export. Where some sky already reaches, the gap is our estimate of the sky. On a solid block
	// the number can't say which side was lit, and spreading it would light both sides of a wall.
	skies := newQueue()
	for at := 0; at < len(s.blocks); at += 5 {
		x, y, z, light := int(s.blocks[at]), int(s.blocks[at+1]), int(s.blocks[at+2]), int(s.blocks[at+4])
		n, i := s.section(x, y, z), local(x, y, z)
		if s.opaque[s.blocks[at+3]] || light <= int(max(s.sky[n][i], s.block[n][i])) {
			continue
		}
		if s.sky[n][i] > 0 {
			s.set(s.sky, x, y, z, light)
			skies.add(x, y, z)
		} else {
			s.set(s.block, x, y, z, light)
			queue.add(x, y, z)
		}
	}
	s.flood(s.block, queue)
	s.flood(s.sky, skies)
}

func (s *Scene) set(light []*lightSection, x, y, z, level int) {
	n := s.section(x, y, z)
	a := light[n]
	if a == darkSection || a == skySection {
		c := *a
		a = &c
		light[n] = a
	}
	a[local(x, y, z)] = byte(level)
}

// skyColumn lets daylight fall straight down one 16 by 16 column of sections.
func (s *Scene) skyColumn(cx, cz int) {
	var level [256]byte
	var above [256]int // state in the cell above, or -1
	for i := range level {
		level[i], above[i] = 15, -1
	}
	open := true // nothing has touched this column's light yet
	for cy := s.sy - 1; cy >= 0; cy-- {
		n := (cy*s.sz+cz)*s.sx + cx
		c := s.cells[n]
		if c == nil && open {
			s.sky[n] = skySection
			continue
		}
		out := new(lightSection)
		var left byte
		open = false
		for y := 15; y >= 0; y-- {
			for i := 0; i < 256; i++ {
				state := -1
				if c != nil {
					state = int(c[y<<8|i]) - 1
				}
				if level[i] > 0 {
					if s.blocked(above[i], state, 0) {
						level[i] = 0
					} else if state >= 0 && s.states[state].Dims != 0 {
						level[i]--
					}
				}
				above[i] = state
				out[y<<8|i] = level[i]
				left |= level[i]
			}
		}
		if left != 0 {
			s.sky[n] = out
		}
	}
}

// seedSky queues only lit cells with a dimmer neighbour, which leaves out nearly all of the open air.
func (s *Scene) seedSky(queue *queue) {
	n := 0
	for cy := 0; cy < s.sy; cy++ {
		for cz := 0; cz < s.sz; cz++ {
			for cx := 0; cx < s.sx; cx, n = cx+1, n+1 {
				a := s.sky[n]
				if a == darkSection {
					continue
				}
				for i := 0; i < sectionSize; i++ {
					x, z, y := i&15, i>>4&15, i>>8
					if a == skySection && x > 0 && x < 15 && z > 0 && z < 15 && y > 0 && y < 15 {
						i += 14 - x
						continue
					}
					x += cx << 4
					y += cy << 4
					z += cz << 4
					if a[i] < 2 || !s.inside(x, y, z) {
						continue
					}
					for d := 0; d < 6; d++ {
						X, Y, Z := x+stepX[d], y+stepY[d], z+stepZ[d]
						if !s.inside(X, Y, Z) || int(s.sky[s.section(X, Y, Z)][local(X, Y, Z)])+1 >= int(a[i]) {
							continue
						}
						if s.blocked(s.cell(x, y, z), s.cell(X, Y, Z), d) {
							continue
						}
						queue.add(x, y, z)
						break
					}
				}
			}
		}
	}
}

func (s *Scene) flood(light []*lightSection, queue *queue) {
	for queue.size > 0 {
		x, y, z := queue.remove()
		level, from := int(light[s.section(x, y, z)][local(x, y, z)]), s.cell(x, y, z)
		if level < 2 {
			continue
		}
		for d := 0; d < 6; d++ {
			X, Y, Z := x+stepX[d], y+stepY[d], z+stepZ[d]
			if !s.inside(X, Y, Z) || int(light[s.section(X, Y, Z)][local(X, Y, Z)])+1 >= level || s.blocked(from, s.cell(X, Y, Z), d) {
				continue
			}
			s.set(light, X, Y, Z, level-1)
			queue.add(X, Y, Z)
		}
	}
}

// queue is a growing ring, so a flood only holds its frontier.
type queue struct {
	ring       []uint64
	head, size int
}

func newQueue() *queue { return &queue{ring: make([]uint64, 1<<12)} }

func (q *queue) add(x, y, z int) {
	if q.size == len(q.ring) {
		grown := make([]uint64, q.size*2)
		copy(grown, q.ring[q.head:])
		copy(grown[q.size-q.head:], q.ring[:q.head])
		q.ring, q.head = grown, 0
	}
	q.ring[(q.head+q.size)&(len(q.ring)-1)] = uint64(z)<<42 | uint64(y)<<21 | uint64(x)
	q.size++
}

func (q *queue) remove() (x, y, z int) {
	v := q.ring[q.head]
	q.head = (q.head + 1) & (len(q.ring) - 1)
	q.size--
	return int(v & 0x1FFFFF), int(v >> 21 & 0x1FFFFF), int(v >> 42)
}
