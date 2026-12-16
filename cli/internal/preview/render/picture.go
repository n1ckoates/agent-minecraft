package render

import (
	"errors"
	"fmt"
	"image"
	"image/color"
	"image/draw"
	_ "image/gif"
	_ "image/jpeg"
	"io"
	"math"
	"os"
	"path/filepath"
	"strconv"
)

var (
	background = color.RGBA{25, 26, 29, 255}
	failedTile = color.RGBA{70, 28, 28, 255}
	white      = color.RGBA{255, 255, 255, 255}
)

// checkSize rejects pictures over 8192 pixels per side or 16 megapixels.
func checkSize(w, h int) error {
	if w < 1 || h < 1 || w > 8192 || h > 8192 || int64(w)*int64(h) > 16777216 {
		return errors.New("Image size exceeds 8192 per side or 16 megapixels")
	}
	return nil
}

// readImage decodes a picture and checks its size.
func readImage(path string) (image.Image, error) {
	f, err := os.Open(path)
	if err != nil {
		return nil, err
	}
	defer f.Close()
	img, _, err := image.Decode(f)
	if err != nil {
		return nil, fmt.Errorf("Unreadable image: %s", path)
	}
	if err := checkSize(img.Bounds().Dx(), img.Bounds().Dy()); err != nil {
		return nil, err
	}
	return img, nil
}

// move renames a file, copying it when the destination is on another file system.
func move(from, to string) error {
	if err := os.Rename(from, to); err == nil {
		return nil
	}
	src, err := os.Open(from)
	if err != nil {
		return err
	}
	defer src.Close()
	tmp, err := os.CreateTemp(filepath.Dir(to), ".preview-*")
	if err != nil {
		return err
	}
	_, err = io.Copy(tmp, src)
	if cerr := tmp.Close(); err == nil {
		err = cerr
	}
	if err == nil {
		err = os.Rename(tmp.Name(), to)
	}
	if err != nil {
		os.Remove(tmp.Name())
		return err
	}
	return os.Remove(from)
}

// round matches Java's Math.round for non-negative values.
func round(x float64) int { return int(math.Floor(x + 0.5)) }

func ceilDiv(a, b int) int { return (a + b - 1) / b }

// scaled resamples src to w by h with bilinear filtering in premultiplied color.
func scaled(src image.Image, w, h int) *image.RGBA {
	b := src.Bounds()
	rgba, ok := src.(*image.RGBA)
	if !ok || b.Min != (image.Point{}) {
		rgba = image.NewRGBA(image.Rect(0, 0, b.Dx(), b.Dy()))
		draw.Draw(rgba, rgba.Bounds(), src, b.Min, draw.Src)
	}
	sw, sh := rgba.Bounds().Dx(), rgba.Bounds().Dy()
	dst := image.NewRGBA(image.Rect(0, 0, w, h))
	axis := func(d, dn, sn int) (int, int, float64) {
		s := (float64(d)+0.5)*float64(sn)/float64(dn) - 0.5
		s = math.Max(0, math.Min(s, float64(sn-1)))
		lo := int(s)
		hi := min(lo+1, sn-1)
		return lo, hi, s - float64(lo)
	}
	for y := range h {
		y0, y1, fy := axis(y, h, sh)
		for x := range w {
			x0, x1, fx := axis(x, w, sw)
			p00 := rgba.PixOffset(x0, y0)
			p10 := rgba.PixOffset(x1, y0)
			p01 := rgba.PixOffset(x0, y1)
			p11 := rgba.PixOffset(x1, y1)
			o := dst.PixOffset(x, y)
			for c := range 4 {
				top := float64(rgba.Pix[p00+c])*(1-fx) + float64(rgba.Pix[p10+c])*fx
				bottom := float64(rgba.Pix[p01+c])*(1-fx) + float64(rgba.Pix[p11+c])*fx
				dst.Pix[o+c] = uint8(math.Min(255, math.Round(top*(1-fy)+bottom*fy)))
			}
		}
	}
	return dst
}

// paint draws src scaled to w by h at x, y over dst.
func paint(dst *image.RGBA, src image.Image, x, y, w, h int) {
	draw.Draw(dst, image.Rect(x, y, x+w, y+h), scaled(src, w, h), image.Point{}, draw.Over)
}

func fill(dst *image.RGBA, r image.Rectangle, c color.RGBA) {
	draw.Draw(dst, r, image.NewUniform(c), image.Point{}, draw.Src)
}

// tickSheet lays out folder/TICK.png for every tick, three per row, each labelled with its tick.
func tickSheet(folder string, ticks []int, w, h int, out string) error {
	columns := min(3, len(ticks))
	rows := ceilDiv(len(ticks), columns)
	factor := math.Min(1, math.Min(500.0/float64(w), 360.0/float64(h)))
	width := max(1, round(float64(w)*factor))
	height := max(1, round(float64(h)*factor))
	sheet := image.NewRGBA(image.Rect(0, 0, columns*width, rows*(height+28)))
	fill(sheet, sheet.Bounds(), background)
	for i, tick := range ticks {
		x, y := i%columns*width, i/columns*(height+28)
		img, err := readImage(filepath.Join(folder, strconv.Itoa(tick)+".png"))
		if err != nil {
			return err
		}
		paint(sheet, img, x, y, width, height)
		drawText(sheet, x+9, y+height+19, "tick "+strconv.Itoa(tick), white)
	}
	return writePNG(out, sheet)
}

// contactSheet draws labelled thumbnails in view order, at most 8192 pixels per side. An empty
// path marks a failed view, which shows a dark tile.
func contactSheet(names, pictures []string, out string) error {
	n, label, gap := len(names), 24, 6
	columns := max(1, min(n, int(math.Ceil(math.Sqrt(float64(n))))))
	rows := ceilDiv(n, columns)
	boxW := math.Min(420, float64((8192-gap)/columns-gap))
	boxH := math.Min(300, float64((8192-gap)/rows-gap-label))
	images := make([]image.Image, n)
	cellW, cellH := 1, 1
	for i, p := range pictures {
		if p == "" {
			continue
		}
		img, err := readImage(p)
		if err != nil {
			return err
		}
		images[i] = img
		iw, ih := float64(img.Bounds().Dx()), float64(img.Bounds().Dy())
		f := math.Min(1, math.Min(boxW/iw, boxH/ih))
		cellW = max(cellW, round(iw*f))
		cellH = max(cellH, round(ih*f))
	}
	width, height := gap+columns*(cellW+gap), gap+rows*(cellH+label+gap)
	if err := checkSize(width, height); err != nil {
		return err
	}
	sheet := image.NewRGBA(image.Rect(0, 0, width, height))
	fill(sheet, sheet.Bounds(), background)
	for i := range n {
		x, y := gap+i%columns*(cellW+gap), gap+i/columns*(cellH+label+gap)
		text := names[i]
		if img := images[i]; img == nil {
			fill(sheet, image.Rect(x, y, x+cellW, y+cellH), failedTile)
			text += " (failed)"
		} else {
			iw, ih := float64(img.Bounds().Dx()), float64(img.Bounds().Dy())
			f := math.Min(1, math.Min(float64(cellW)/iw, float64(cellH)/ih))
			w, h := round(iw*f), round(ih*f)
			paint(sheet, img, x+(cellW-w)/2, y+(cellH-h)/2, w, h)
		}
		for len(text) > 1 && textWidth(text) > cellW {
			text = text[:len(text)-1]
		}
		drawText(sheet, x+2, y+cellH+label-7, text, white)
	}
	return writePNG(out, sheet)
}
