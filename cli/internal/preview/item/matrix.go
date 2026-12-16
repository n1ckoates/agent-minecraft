package item

import "math"

// mat is a 4x4 matrix, row-major, acting on column vectors.
type mat [16]float64

type vec3 = [3]float64

const (
	degrees = 0.017453292519943295 // Java's Math.toRadians factor
	radians = 57.29577951308232    // and Math.toDegrees
)

func identity() mat { return scale(1, 1, 1) }

func scale(x, y, z float64) mat {
	return mat{x, 0, 0, 0, 0, y, 0, 0, 0, 0, z, 0, 0, 0, 0, 1}
}

func translate(x, y, z float64) mat {
	return mat{1, 0, 0, x, 0, 1, 0, y, 0, 0, 1, z, 0, 0, 0, 1}
}

// rotate takes degrees and composes like JOML's rotationXYZ, so z acts first.
func rotate(x, y, z float64) mat {
	a, b := math.Cos(x*degrees), math.Sin(x*degrees)
	c, d := math.Cos(y*degrees), math.Sin(y*degrees)
	e, f := math.Cos(z*degrees), math.Sin(z*degrees)
	rx := mat{1, 0, 0, 0, 0, a, -b, 0, 0, b, a, 0, 0, 0, 0, 1}
	ry := mat{c, 0, d, 0, 0, 1, 0, 0, -d, 0, c, 0, 0, 0, 0, 1}
	rz := mat{e, -f, 0, 0, f, e, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1}
	return multiply(multiply(rx, ry), rz)
}

func multiply(a, b mat) mat {
	var m mat
	for i := 0; i < 4; i++ {
		for j := 0; j < 4; j++ {
			for k := 0; k < 4; k++ {
				m[i*4+j] += float64(a[i*4+k] * b[k*4+j])
			}
		}
	}
	return m
}

func apply(m mat, x, y, z float64) vec3 {
	return vec3{
		float64(m[0]*x) + float64(m[1]*y) + float64(m[2]*z) + m[3],
		float64(m[4]*x) + float64(m[5]*y) + float64(m[6]*z) + m[7],
		float64(m[8]*x) + float64(m[9]*y) + float64(m[10]*z) + m[11],
	}
}

// dot rounds each product, as Java does: Go may otherwise fuse a multiply and add, and a sign
// decided by rounding noise would then differ from the original's.
func dot(a, b vec3) float64 {
	return float64(a[0]*b[0]) + float64(a[1]*b[1]) + float64(a[2]*b[2])
}

func cross(p *[4]vec3) vec3 {
	ax, ay, az := p[1][0]-p[0][0], p[1][1]-p[0][1], p[1][2]-p[0][2]
	bx, by, bz := p[3][0]-p[0][0], p[3][1]-p[0][1], p[3][2]-p[0][2]
	return vec3{float64(ay*bz) - float64(az*by), float64(az*bx) - float64(ax*bz), float64(ax*by) - float64(ay*bx)}
}

// transformation reads an item model's transformation: sixteen numbers row-major, or translation,
// left rotation, scale and right rotation.
func transformation(e any) mat {
	if _, ok := e.([]any); ok {
		var m mat
		copy(m[:], vector(e, "transformation", 16))
		return m
	}
	o := asObject(e, "transformation")
	t := []float64{0, 0, 0}
	if has(o, "translation") {
		t = vector(o["translation"], "translation", 3)
	}
	s := []float64{1, 1, 1}
	if has(o, "scale") {
		s = vector(o["scale"], "scale", 3)
	}
	return multiply(
		multiply(translate(t[0], t[1], t[2]), quaternion(o["left_rotation"])),
		multiply(scale(s[0], s[1], s[2]), quaternion(o["right_rotation"])))
}

func quaternion(e any) mat {
	if e == nil {
		return identity()
	}
	var x, y, z, w float64
	if o, ok := e.(object); ok {
		half := number(o, "angle", 0) / 2
		axis := vector(o["axis"], "axis", 3)
		x = axis[0] * math.Sin(half)
		y = axis[1] * math.Sin(half)
		z = axis[2] * math.Sin(half)
		w = math.Cos(half)
	} else {
		q := vector(e, "rotation", 4)
		x, y, z, w = q[0], q[1], q[2], q[3]
	}
	n := math.Sqrt(float64(x*x) + float64(y*y) + float64(z*z) + float64(w*w))
	x /= n
	y /= n
	z /= n
	w /= n
	return mat{
		1 - float64(2*(float64(y*y)+float64(z*z))), 2 * (float64(x*y) - float64(z*w)), 2 * (float64(x*z) + float64(y*w)), 0,
		2 * (float64(x*y) + float64(z*w)), 1 - float64(2*(float64(x*x)+float64(z*z))), 2 * (float64(y*z) - float64(x*w)), 0,
		2 * (float64(x*z) - float64(y*w)), 2 * (float64(y*z) + float64(x*w)), 1 - float64(2*(float64(x*x)+float64(y*y))), 0,
		0, 0, 0, 1,
	}
}

// display is ItemTransform.apply for a right-hand context, ending at the model's own corner origin.
func display(displays object, context string) mat {
	o := child(displays, context)
	r := []float64{0, 0, 0}
	if has(o, "rotation") {
		r = vector(o["rotation"], "rotation", 3)
	}
	t := []float64{0, 0, 0}
	if has(o, "translation") {
		t = vector(o["translation"], "translation", 3)
	}
	s := []float64{1, 1, 1}
	if has(o, "scale") {
		s = vector(o["scale"], "scale", 3)
	}
	for i := 0; i < 3; i++ {
		t[i] = clamp(t[i], -80, 80) / 16
		s[i] = clamp(s[i], -4, 4)
	}
	return multiply(
		multiply(translate(t[0], t[1], t[2]), rotate(r[0], r[1], r[2])),
		multiply(scale(s[0], s[1], s[2]), translate(-.5, -.5, -.5)))
}
