// Package world renders first-person pictures of an exported block grid on the CPU, shaded the
// way the vanilla client lights blocks. It is a port of the preview module's WorldRenderer,
// WorldRendererScene and WorldRendererTracer and keeps their float32 arithmetic.
package world

import "math"

// V is a point or direction in world units.
type V struct{ X, Y, Z float32 }

// At returns the coordinate on axis 0 (x), 1 (y) or 2 (z).
func (a V) At(i int) float32 {
	switch i {
	case 0:
		return a.X
	case 1:
		return a.Y
	}
	return a.Z
}

func (a V) Add(b V) V { return V{a.X + b.X, a.Y + b.Y, a.Z + b.Z} }
func (a V) Sub(b V) V { return V{a.X - b.X, a.Y - b.Y, a.Z - b.Z} }

// Scale multiplies every coordinate by s.
func (a V) Scale(s float32) V { return V{a.X * s, a.Y * s, a.Z * s} }

// Mul multiplies coordinate by coordinate.
func (a V) Mul(b V) V { return V{a.X * b.X, a.Y * b.Y, a.Z * b.Z} }

// Dot rounds each product to float32 before adding, as Java does.
func (a V) Dot(b V) float32 { return float32(a.X*b.X) + float32(a.Y*b.Y) + float32(a.Z*b.Z) }

// Norm scales to unit length.
func (a V) Norm() V { return a.Scale(1 / float32(math.Sqrt(float64(a.Dot(a))))) }

// Texture is straight RGBA, row by row from the top. Partial marks textures with alpha between
// fully clear and fully solid, which blend instead of cutting out.
type Texture struct {
	W, H    int
	Partial bool
	RGBA    []byte
}

// Quad is one textured parallelogram: corner P, edges EU and EV, outward normal N, texture
// coordinates U + a*UU + b*VU and V + a*UV + b*VV at edge fractions a and b, RGB Tint and face
// Shade. Tex indexes Baked.Textures. Cull is the face direction (0..5: down, up, north, south,
// west, east) a neighbour may hide it from, or -1. Glow is the minimum block light, or for AO -2
// a fixed block | sky << 4 brightness. AO is 0 for flat light, 1 for smooth light and corner
// occlusion, -1 or -2 for code-drawn models lit once at their anchor. Fluid is the fluid kind (2
// draws unlit) and Facing the face direction used for smooth light.
type Quad struct {
	P, EU, EV, N         V
	U, V, UU, UV, VU, VV float32
	Tint                 V
	Shade                float32
	Tex, Cull, Glow, AO  int
	Fluid, Facing        int
}

// Choice is one weighted model of a block state part.
type Choice struct{ Weight, Model int }

// State describes one block state. Opaque blocks hide and darken neighbours; Block holds six bits,
// one per direction, of faces that stop light; Dims lowers falling daylight by one; Same hides
// faces between equal Names; Emit is block light 0..15. Fluid states also draw Open, or Full when
// the same fluid is above. Each part draws one weighted choice.
type State struct {
	Name, Opaque, Block, Dims, Same, Emit, Fluid, Open, Full int
	Parts                                                    [][]Choice
}

// Baked is shared block geometry in world units, keyed by block state string.
type Baked struct {
	Textures []Texture
	Models   [][]Quad
	States   map[string]State
}

// View is a camera: eye position, yaw and pitch in degrees, picture size, vertical field of view
// in degrees, Samples by Samples rays per pixel, and the loaded radius in blocks.
type View struct {
	X, Y, Z, Yaw, Pitch float64
	Width, Height       int
	FOV                 float64
	Samples             int
	Night               bool
	Brightness          float64
	Fullbright          bool
	Distance            float64
}

// Prop places entity model Model with its local origin at the corner of world cell X, Y, Z. Props
// are drawn in place but left out of the light flood.
type Prop struct{ Model, X, Y, Z int }
