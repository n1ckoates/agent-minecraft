package item

import (
	"bytes"
	"encoding/json"
	"image"
	"image/color"
	_ "image/gif"
	_ "image/jpeg"
	_ "image/png"
)

// Texture is the first frame of a texture as non-premultiplied ARGB.
type Texture struct {
	W, H int
	ARGB []uint32
}

func (t *Texture) at(x, y int) uint32 { return t.ARGB[y*t.W+x] }

func (t *Texture) clear(x, y int) bool {
	return x < 0 || y < 0 || x >= t.W || y >= t.H || t.at(x, y)>>24 == 0
}

// missing is the client's magenta and black check, so a broken reference is as obvious here as in
// game.
func missing() *Texture {
	p := make([]uint32, 256)
	for i := range p {
		if (i%16 < 8) == (i/16 < 8) {
			p[i] = 0xff000000
		} else {
			p[i] = 0xfff800f8
		}
	}
	return &Texture{16, 16, p}
}

func (m *models) load(id string) *Texture {
	data, err := m.assets.Read("textures", id, ".png")
	must(err)
	if data == nil {
		m.warn("missing texture '" + qualify(id) + "'; drawing the missing-texture checkerboard")
		return missing()
	}
	img, _, err := image.Decode(bytes.NewReader(data))
	if err != nil {
		throw(nil, "Unreadable texture '%s'", id)
	}
	b := img.Bounds()
	w, h := b.Dx(), b.Dy()
	top, left, fw, fh := 0, 0, w, h
	meta, err := m.assets.Read("textures", id, ".png.mcmeta")
	must(err)
	if meta != nil {
		var root object
		if err := json.Unmarshal(meta, &root); err != nil {
			throw(nil, "Invalid JSON in textures/%s.png.mcmeta: %v", id, err)
		}
		if has(root, "animation") {
			a := child(root, "animation")
			side := min(w, h)
			fw = javaInt(number(a, "width", float64(pick(has(a, "height"), w, side))))
			fh = javaInt(number(a, "height", float64(pick(has(a, "width"), h, side))))
			first := 0
			if frames := array(a, "frames"); len(frames) > 0 {
				if f, ok := frames[0].(object); ok {
					first = javaInt(number(f, "index", 0))
				} else {
					first = javaInt(asNumber(frames[0], "frames"))
				}
			}
			if fw <= 0 || fh <= 0 || fw > w {
				throw(nil, "Texture '%s' has %dx%d animation frames in a %dx%d image", id, fw, fh, w, h)
			}
			left = first % (w / fw) * fw
			top = first / (w / fw) * fh
			if left < 0 || top < 0 || left+fw > w || top+fh > h {
				throw(nil, "Texture '%s' has no animation frame %d", id, first)
			}
		}
	}
	argb := make([]uint32, fw*fh)
	for y := 0; y < fh; y++ {
		for x := 0; x < fw; x++ {
			argb[y*fw+x] = pixel(img, b.Min.X+left+x, b.Min.Y+top+y)
		}
	}
	return &Texture{fw, fh, argb}
}

func pick(c bool, a, b int) int {
	if c {
		return a
	}
	return b
}

// pixel reads stored samples without colour management, as the original does for grey images.
func pixel(img image.Image, x, y int) uint32 {
	var c color.NRGBA
	switch i := img.(type) {
	case *image.NRGBA:
		c = i.NRGBAAt(x, y)
	case *image.Gray:
		l := i.GrayAt(x, y).Y
		c = color.NRGBA{l, l, l, 255}
	case *image.Gray16:
		l := uint8(uint32(i.Gray16At(x, y).Y) * 255 / 65535)
		c = color.NRGBA{l, l, l, 255}
	case *image.NRGBA64:
		p := i.NRGBA64At(x, y)
		c = color.NRGBA{eight(p.R), eight(p.G), eight(p.B), eight(p.A)}
	case *image.RGBA64:
		p := i.RGBA64At(x, y)
		if p.A == 0xffff {
			c = color.NRGBA{eight(p.R), eight(p.G), eight(p.B), 255}
		} else {
			c = color.NRGBAModel.Convert(p).(color.NRGBA)
		}
	case *image.Paletted:
		c = color.NRGBAModel.Convert(i.Palette[i.ColorIndexAt(x, y)]).(color.NRGBA)
	default:
		c = color.NRGBAModel.Convert(img.At(x, y)).(color.NRGBA)
	}
	return uint32(c.A)<<24 | uint32(c.R)<<16 | uint32(c.G)<<8 | uint32(c.B)
}

func eight(v uint16) uint8 {
	return uint8((uint32(v)*255 + 32767) / 65535)
}
