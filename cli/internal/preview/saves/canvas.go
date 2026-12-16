package saves

import (
	"image"
	"image/color"

	"github.com/n1ckoates/agent-minecraft/cli/internal/preview/pictures"
)

// canvas draws opaque pixels, clipped to the image.
type canvas struct{ img *image.RGBA }

func (c *canvas) set(x, y, rgb int) {
	if image.Pt(x, y).In(c.img.Rect) {
		c.img.SetRGBA(x, y, color.RGBA{uint8(rgb >> 16), uint8(rgb >> 8), uint8(rgb), 255})
	}
}

func (c *canvas) fill(x, y, w, h, rgb int) {
	for j := y; j < y+h; j++ {
		for i := x; i < x+w; i++ {
			c.set(i, j, rgb)
		}
	}
}

func (c *canvas) outline(x, y, w, h, rgb int) {
	c.fill(x, y, w, 1, rgb)
	c.fill(x, y+h-1, w, 1, rgb)
	c.fill(x, y, 1, h, rgb)
	c.fill(x+w-1, y, 1, h, rgb)
}

// text draws s with its baseline at y. Bold doubles each stroke one pixel to the right.
func (c *canvas) text(s string, x, y, rgb int, bold bool) {
	pictures.Text(c.img, x, y, s, color.RGBA{uint8(rgb >> 16), uint8(rgb >> 8), uint8(rgb), 255}, bold, 1)
}
