package render

import (
	"image"
	"image/color"
	"image/draw"
	"io"
	"math"
	"os"
	"path/filepath"

	"github.com/n1ckoates/agent-minecraft/cli/internal/preview/pictures"
)

var (
	background = color.RGBA{25, 26, 29, 255}
	failedTile = color.RGBA{70, 28, 28, 255}
	white      = color.RGBA{255, 255, 255, 255}
)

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

func fill(dst *image.RGBA, r image.Rectangle, c color.RGBA) {
	draw.Draw(dst, r, image.NewUniform(c), image.Point{}, draw.Src)
}

func tickSheet(folder string, ticks []int, w, h int, out string) error {
	img, err := pictures.EffectPicture(folder, ticks, w, h)
	if err != nil {
		return err
	}
	return pictures.WritePNG(out, img)
}

// contactSheet draws labelled thumbnails in view order, at most 8192 pixels per side. An empty
// path marks a failed view, which shows a dark tile.
func contactSheet(names, paths []string, out string) error {
	n, label, gap := len(names), 24, 6
	columns := max(1, min(n, int(math.Ceil(math.Sqrt(float64(n))))))
	rows := ceilDiv(n, columns)
	boxW := math.Min(420, float64((8192-gap)/columns-gap))
	boxH := math.Min(300, float64((8192-gap)/rows-gap-label))
	images := make([]*image.NRGBA, n)
	cellW, cellH := 1, 1
	for i, p := range paths {
		if p == "" {
			continue
		}
		img, err := pictures.ReadImage(p)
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
	if err := pictures.CheckSize(width, height); err != nil {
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
			left, top := x+(cellW-w)/2, y+(cellH-h)/2
			pictures.ScaleOver(sheet, image.Rect(left, top, left+w, top+h), img)
		}
		for len(text) > 1 && pictures.TextWidth(text)+len(text) > cellW {
			text = text[:len(text)-1]
		}
		pictures.Text(sheet, x+2, y+cellH+label-7, text, white, true, 1)
	}
	return pictures.WritePNG(out, sheet)
}
