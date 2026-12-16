package world

import (
	"bytes"
	"image"
	"image/color"
	_ "image/gif"  // ImageIO, which the original baker used, also read these
	_ "image/jpeg" // under a .png name
	_ "image/png"
	"strings"
)

// bakePixels returns RGBA bytes as stored in the file, without gamma or
// premultiplication, so greyscale and translucent texels keep their values.
func bakePixels(img image.Image) []byte {
	bounds := img.Bounds()
	w, h := bounds.Dx(), bounds.Dy()
	out := make([]byte, w*h*4)
	at := 0
	for y := bounds.Min.Y; y < bounds.Max.Y; y++ {
		for x := bounds.Min.X; x < bounds.Max.X; x++ {
			var c color.NRGBA
			switch m := img.(type) {
			case *image.Gray:
				g := m.GrayAt(x, y).Y
				c = color.NRGBA{g, g, g, 255}
			case *image.Gray16:
				g := uint8(m.Gray16At(x, y).Y >> 8)
				c = color.NRGBA{g, g, g, 255}
			case *image.NRGBA:
				c = m.NRGBAAt(x, y)
			case *image.NRGBA64:
				p := m.NRGBA64At(x, y)
				c = color.NRGBA{uint8(p.R >> 8), uint8(p.G >> 8), uint8(p.B >> 8), uint8(p.A >> 8)}
			case *image.RGBA64:
				p := m.RGBA64At(x, y)
				if p.A == 0xffff {
					c = color.NRGBA{uint8(p.R >> 8), uint8(p.G >> 8), uint8(p.B >> 8), 255}
				} else {
					c = color.NRGBAModel.Convert(p).(color.NRGBA)
				}
			case *image.Paletted:
				c = color.NRGBAModel.Convert(m.Palette[m.ColorIndexAt(x, y)]).(color.NRGBA)
			default:
				c = color.NRGBAModel.Convert(img.At(x, y)).(color.NRGBA)
			}
			out[at], out[at+1], out[at+2], out[at+3] = c.R, c.G, c.B, c.A
			at += 4
		}
	}
	return out
}

func (b *baker) texture(name string, translucent bool) int {
	key := bakeTextureKey{name, translucent}
	if known, ok := b.textureIDs[key]; ok {
		return known
	}
	data := b.read("textures", name, ".png")
	var img image.Image
	if data != nil {
		// Bound the decoded pixel count too. A small PNG may expand to gigabytes.
		cfg, _, err := image.DecodeConfig(bytes.NewReader(data))
		if err == nil && cfg.Height > 0 && cfg.Width <= (64<<20)/cfg.Height {
			img, _, _ = image.Decode(bytes.NewReader(data))
		}
	}
	var w, h int
	var px []byte
	if img == nil {
		if data == nil {
			b.missing["texture "+name] = true
		} else {
			b.missing["texture "+name+" (unreadable PNG)"] = true
		}
		w, h = 2, 2
		px = []byte{248, 0, 248, 255, 0, 0, 0, 255, 0, 0, 0, 255, 248, 0, 248, 255}
	} else {
		w, h = img.Bounds().Dx(), img.Bounds().Dy()
		px = bakePixels(img)
		if h > w && b.read("textures", name, ".png.mcmeta") != nil { // first frame of an animation
			h = w
			px = append([]byte(nil), px[:w*w*4]...)
		}
	}
	opaque, soft := true, false
	for i := 3; i < len(px); i += 4 {
		a := px[i]
		opaque = opaque && a == 255
		soft = soft || (a > 25 && a < 230)
	}
	block := strings.HasPrefix(name, "block/") || strings.Contains(name, ":block/")
	id := len(b.textures)
	b.textures = append(b.textures, Texture{W: w, H: h, Partial: translucent || (block && soft), RGBA: px})
	b.solid = append(b.solid, opaque)
	b.textureIDs[key] = id
	return id
}
