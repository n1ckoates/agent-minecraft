package session

import (
	"fmt"
	"image"
	"image/color"
	"image/draw"
	"math"

	"github.com/n1ckoates/agent-minecraft/cli/internal/preview/pictures"
)

// annotate paints only the captured PNG. The game's framebuffer and recordings stay clean.
func annotate(path string, rows []any) error {
	src, err := pictures.ReadImage(path)
	if err != nil {
		return err
	}
	dst := image.NewRGBA(src.Bounds())
	draw.Draw(dst, dst.Bounds(), src, image.Point{}, draw.Src)
	occupied := []image.Rectangle{}
	for _, row := range rows {
		label, ok := row.(object)
		if !ok {
			return fmt.Errorf("invalid screenshot annotation")
		}
		ref, _ := label["ref"].(string)
		x, xok := label["x"].(float64)
		y, yok := label["y"].(float64)
		if ref == "" || !xok || !yok || x < 0 || x > 1 || y < 0 || y > 1 {
			return fmt.Errorf("invalid annotation for %q", ref)
		}
		point := image.Pt(int(math.Round(x*float64(src.Bounds().Dx()-1))), int(math.Round(y*float64(src.Bounds().Dy()-1))))
		scale := max(1, min(3, src.Bounds().Dx()/900))
		if width, ok := label["width"].(float64); ok {
			scale = max(1, min(scale, int(width*float64(src.Bounds().Dx()))/(pictures.TextWidth(ref)+4)))
		}
		size := image.Pt((pictures.TextWidth(ref)+4)*scale, 13*scale)
		// Anchor large controls near their left edge to keep the caption legible.
		anchor := point
		if width, ok := label["width"].(float64); ok && int(width*float64(src.Bounds().Dx())) >= size.X*4 {
			anchor.X -= (int(width*float64(src.Bounds().Dx()))-size.X)/2 - 4*scale
		}
		rect := labelRect(dst.Bounds(), anchor, size, occupied)
		occupied = append(occupied, rect)
		ink := color.RGBA{255, 227, 95, 255}
		dark := color.RGBA{16, 28, 53, 255}
		fill := func(r image.Rectangle, c color.RGBA) { draw.Draw(dst, r, image.NewUniform(c), image.Point{}, draw.Src) }
		// Keep a short leader to the exact hit point when neighbouring labels displace a tag.
		end := image.Pt(max(rect.Min.X, min(rect.Max.X-1, anchor.X)), max(rect.Min.Y, min(rect.Max.Y-1, anchor.Y)))
		delta := end.Sub(anchor)
		steps := max(1, max(absInt(delta.X), absInt(delta.Y)))
		for i := 0; i <= steps; i++ {
			p := anchor.Add(delta.Mul(i).Div(steps))
			fill(image.Rectangle{Min: p, Max: p.Add(image.Pt(scale, scale))}, ink)
		}
		fill(rect, ink)
		fill(rect.Inset(scale), dark)
		pictures.Text(dst, rect.Min.X+2*scale, rect.Min.Y+9*scale, ref, ink, false, scale)
		label["px"], label["py"] = point.X, point.Y
		delete(label, "width")
		delete(label, "x")
		delete(label, "y")
	}
	return pictures.WritePNG(path, dst)
}

func absInt(n int) int {
	if n < 0 {
		return -n
	}
	return n
}

func labelRect(bounds image.Rectangle, point, size image.Point, used []image.Rectangle) image.Rectangle {
	place := func(dx, dy int) image.Rectangle {
		x := max(0, min(point.X+dx, bounds.Dx()-size.X))
		y := max(0, min(point.Y+dy, bounds.Dy()-size.Y))
		return image.Rect(x, y, x+size.X, y+size.Y)
	}
	first := place(-size.X/2, -size.Y-2)
	for step := 0; step < 8; step++ {
		for _, dy := range []int{-size.Y - 2 - step*(size.Y+2), 2 + step*(size.Y+2)} {
			r := place(-size.X/2, dy)
			free := true
			for _, old := range used {
				if old.Overlaps(r) {
					free = false
					break
				}
			}
			if free {
				return r
			}
		}
	}
	return first
}
