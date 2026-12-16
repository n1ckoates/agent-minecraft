// Adapted from fdlibm (k_sin.c, k_cos.c and e_rem_pio2.c).
// Copyright (C) 1993 by Sun Microsystems, Inc. All rights reserved.
//
// Developed at SunSoft, a Sun Microsystems, Inc. business.
// Permission to use, copy, modify, and distribute this
// software is freely granted, provided that this notice
// is preserved.

package world

import "math"

// bakeSin and bakeCos follow fdlibm, as Java's StrictMath does, so rotated
// normals that sit exactly between two directions pick the same facing as
// the original baker. math.Sin and math.Cos can differ in the last bit.
// Arguments beyond 2^19·π/2 radians fall back to the math package.

func bakeHigh(x float64) int32 { return int32(math.Float64bits(x) >> 32) }

func bakeKernelSin(x, y float64, iy int) float64 {
	const (
		s1 = -1.66666666666666324348e-01
		s2 = 8.33333333332248946124e-03
		s3 = -1.98412698298579493134e-04
		s4 = 2.75573137070700676789e-06
		s5 = -2.50507602534068634195e-08
		s6 = 1.58969099521155010221e-10
	)
	if bakeHigh(x)&0x7fffffff < 0x3e400000 && int(x) == 0 {
		return x
	}
	z := float64(x * x)
	v := float64(z * x)
	r := s2 + float64(z*(s3+float64(z*(s4+float64(z*(s5+float64(z*s6)))))))
	if iy == 0 {
		return x + float64(v*(s1+float64(z*r)))
	}
	return x - (float64(float64(z*(float64(0.5*y)-float64(v*r)))-y) - float64(v*s1))
}

func bakeKernelCos(x, y float64) float64 {
	const (
		c1 = 4.16666666666666019037e-02
		c2 = -1.38888888888741095749e-03
		c3 = 2.48015872894767294178e-05
		c4 = -2.75573143513906633035e-07
		c5 = 2.08757232129817482790e-09
		c6 = -1.13596475577881948265e-11
	)
	ix := bakeHigh(x) & 0x7fffffff
	if ix < 0x3e400000 && int(x) == 0 {
		return 1
	}
	z := float64(x * x)
	r := float64(z * (c1 + float64(z*(c2+float64(z*(c3+float64(z*(c4+float64(z*(c5+float64(z*c6)))))))))))
	if ix < 0x3fd33333 {
		return 1 - (float64(0.5*z) - (float64(z*r) - float64(x*y)))
	}
	qx := 0.28125
	if ix <= 0x3fe90000 {
		qx = math.Float64frombits(uint64(uint32(ix-0x00200000)) << 32)
	}
	hz := float64(0.5*z) - qx
	return (1 - qx) - (hz - (float64(z*r) - float64(x*y)))
}

// bakeRemPio2 reduces x by multiples of π/2, returning the multiple and the
// remainder as a head and tail. ok is false for arguments it cannot reduce.
func bakeRemPio2(x float64) (n int, y0, y1 float64, ok bool) {
	const (
		invpio2 = 6.36619772367581382433e-01
		pio2_1  = 1.57079632673412561417e+00
		pio2_1t = 6.07710050650619224932e-11
		pio2_2  = 6.07710050630396597660e-11
		pio2_2t = 2.02226624879595063154e-21
		pio2_3  = 2.02226624871116645580e-21
		pio2_3t = 8.47842766036889956997e-32
	)
	hx := bakeHigh(x)
	ix := hx & 0x7fffffff
	if ix <= 0x3fe921fb {
		return 0, x, 0, true
	}
	if ix < 0x4002d97c { // |x| < 3π/4
		if hx > 0 {
			z := x - pio2_1
			if ix != 0x3ff921fb {
				y0 = z - pio2_1t
				return 1, y0, (z - y0) - pio2_1t, true
			}
			z -= pio2_2
			y0 = z - pio2_2t
			return 1, y0, (z - y0) - pio2_2t, true
		}
		z := x + pio2_1
		if ix != 0x3ff921fb {
			y0 = z + pio2_1t
			return -1, y0, (z - y0) + pio2_1t, true
		}
		z += pio2_2
		y0 = z + pio2_2t
		return -1, y0, (z - y0) + pio2_2t, true
	}
	if ix > 0x413921fb {
		return 0, 0, 0, false
	}
	t := math.Abs(x)
	n = int(float64(t*invpio2) + 0.5)
	fn := float64(n)
	r := t - float64(fn*pio2_1)
	w := float64(fn * pio2_1t)
	if n < 32 && ix != bakeHigh(float64(n)*(math.Pi/2))&0x7fffffff {
		y0 = r - w
	} else {
		j := ix >> 20
		y0 = r - w
		if i := j - (bakeHigh(y0)>>20)&0x7ff; i > 16 {
			t = r
			w = float64(fn * pio2_2)
			r = t - w
			w = float64(fn*pio2_2t) - ((t - r) - w)
			y0 = r - w
			if i = j - (bakeHigh(y0)>>20)&0x7ff; i > 49 {
				t = r
				w = float64(fn * pio2_3)
				r = t - w
				w = float64(fn*pio2_3t) - ((t - r) - w)
				y0 = r - w
			}
		}
	}
	y1 = (r - y0) - w
	if hx < 0 {
		return -n, -y0, -y1, true
	}
	return n, y0, y1, true
}

func bakeSin(x float64) float64 {
	if math.IsNaN(x) || math.IsInf(x, 0) {
		return math.NaN()
	}
	if bakeHigh(x)&0x7fffffff <= 0x3fe921fb {
		return bakeKernelSin(x, 0, 0)
	}
	n, y0, y1, ok := bakeRemPio2(x)
	if !ok {
		return math.Sin(x)
	}
	switch n & 3 {
	case 0:
		return bakeKernelSin(y0, y1, 1)
	case 1:
		return bakeKernelCos(y0, y1)
	case 2:
		return -bakeKernelSin(y0, y1, 1)
	}
	return -bakeKernelCos(y0, y1)
}

func bakeCos(x float64) float64 {
	if math.IsNaN(x) || math.IsInf(x, 0) {
		return math.NaN()
	}
	if bakeHigh(x)&0x7fffffff <= 0x3fe921fb {
		return bakeKernelCos(x, 0)
	}
	n, y0, y1, ok := bakeRemPio2(x)
	if !ok {
		return math.Cos(x)
	}
	switch n & 3 {
	case 0:
		return bakeKernelCos(y0, y1)
	case 1:
		return -bakeKernelSin(y0, y1, 1)
	case 2:
		return -bakeKernelCos(y0, y1)
	}
	return bakeKernelSin(y0, y1, 1)
}
