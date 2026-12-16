package integration

import (
	"encoding/hex"
	"encoding/json"
	"fmt"
	"image"
	"image/color"
	"image/png"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

// Renders are compared as a coarse grid of average colours, which catches
// changes in geometry, texturing and lighting while tolerating last-bit
// floating point differences between platforms. Regenerate with -update and
// review the diff alongside the PNGs.
const (
	gridSize  = 8
	tolerance = 8 // per 8-bit channel of each cell average
)

type golden struct {
	Width  int      `json:"width"`
	Height int      `json:"height"`
	Grid   []string `json:"grid"` // rows of RRGGBBAA cell averages
}

func readPNG(tb testing.TB, path string) *image.NRGBA {
	tb.Helper()
	f, err := os.Open(path)
	if err != nil {
		tb.Fatal(err)
	}
	defer f.Close()
	img, err := png.Decode(f)
	if err != nil {
		tb.Fatalf("decode %s: %v", path, err)
	}
	b := img.Bounds()
	out := image.NewNRGBA(image.Rect(0, 0, b.Dx(), b.Dy()))
	for y := 0; y < b.Dy(); y++ {
		for x := 0; x < b.Dx(); x++ {
			out.Set(x, y, img.At(b.Min.X+x, b.Min.Y+y))
		}
	}
	return out
}

func signature(img *image.NRGBA) golden {
	w, h := img.Rect.Dx(), img.Rect.Dy()
	g := golden{Width: w, Height: h}
	for row := 0; row < gridSize; row++ {
		var cells []string
		for col := 0; col < gridSize; col++ {
			x0, x1 := col*w/gridSize, max((col+1)*w/gridSize, col*w/gridSize+1)
			y0, y1 := row*h/gridSize, max((row+1)*h/gridSize, row*h/gridSize+1)
			var sum [4]int
			for y := y0; y < y1; y++ {
				for x := x0; x < x1; x++ {
					c := img.NRGBAAt(x, y)
					sum[0] += int(c.R)
					sum[1] += int(c.G)
					sum[2] += int(c.B)
					sum[3] += int(c.A)
				}
			}
			n := (x1 - x0) * (y1 - y0)
			cells = append(cells, fmt.Sprintf("%02x%02x%02x%02x",
				(sum[0]+n/2)/n, (sum[1]+n/2)/n, (sum[2]+n/2)/n, (sum[3]+n/2)/n))
		}
		g.Grid = append(g.Grid, strings.Join(cells, " "))
	}
	return g
}

// matchGolden compares an image with testdata/golden/NAME.json.
func matchGolden(tb testing.TB, name string, img *image.NRGBA) {
	tb.Helper()
	path := filepath.Join("testdata", "golden", name+".json")
	got := signature(img)
	if *update {
		data, _ := json.MarshalIndent(got, "", "  ")
		if err := writeFile(path, append(data, '\n')); err != nil {
			tb.Fatal(err)
		}
		return
	}
	data, err := os.ReadFile(path)
	if err != nil {
		tb.Fatalf("%v (run with -update to create it)", err)
	}
	var want golden
	if err := json.Unmarshal(data, &want); err != nil {
		tb.Fatalf("%s: %v", path, err)
	}
	if got.Width != want.Width || got.Height != want.Height {
		tb.Fatalf("%s: size %dx%d, want %dx%d", name, got.Width, got.Height, want.Width, want.Height)
	}
	if len(want.Grid) != gridSize {
		tb.Fatalf("%s: expected %d rows in golden", path, gridSize)
	}
	for row := range want.Grid {
		wantCells, gotCells := strings.Fields(want.Grid[row]), strings.Fields(got.Grid[row])
		if len(wantCells) != gridSize {
			tb.Fatalf("%s: expected %d cells on row %d", path, gridSize, row)
		}
		for col, cell := range wantCells {
			a, err := hex.DecodeString(cell)
			if err != nil || len(a) != 4 {
				tb.Fatalf("%s: invalid RGBA cell %q at row %d col %d", path, cell, row, col)
			}
			b, _ := hex.DecodeString(gotCells[col])
			for i := range a {
				if d := int(a[i]) - int(b[i]); d > tolerance || d < -tolerance {
					tb.Errorf("%s: cell row %d col %d is %s, want %s ±%d", name, row, col, gotCells[col], cell, tolerance)
					break
				}
			}
		}
	}
}

// nearest names the closest fixture colour, or "" for anything further than
// a shaded fixture colour could be.
func nearest(c color.NRGBA) string {
	if c.A < 128 {
		return "clear"
	}
	best, bestD := "", 1<<30
	for name, p := range map[string]color.NRGBA{
		"red": red, "green": green, "blue": blue, "grey": grey,
		"yellow": yellow, "cyan": cyan, "orange": orange,
	} {
		// Compare chromaticity so that shading does not change the answer.
		s := float64(int(c.R)+int(c.G)+int(c.B)) / float64(int(p.R)+int(p.G)+int(p.B))
		if s == 0 {
			continue
		}
		dr := int(float64(c.R)/s) - int(p.R)
		dg := int(float64(c.G)/s) - int(p.G)
		db := int(float64(c.B)/s) - int(p.B)
		if d := dr*dr + dg*dg + db*db; d < bestD {
			best, bestD = name, d
		}
	}
	if bestD > 40*40 {
		return ""
	}
	return best
}

// colours checks the fixture colour at each pixel.
func colours(tb testing.TB, img *image.NRGBA, want map[image.Point]string) {
	tb.Helper()
	for p, name := range want {
		if got := nearest(img.NRGBAAt(p.X, p.Y)); got != name {
			tb.Errorf("pixel %v is %v (%q), want %q", p, img.NRGBAAt(p.X, p.Y), got, name)
		}
	}
}
