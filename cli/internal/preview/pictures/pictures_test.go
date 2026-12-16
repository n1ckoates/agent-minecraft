package pictures

import (
	"bytes"
	"encoding/binary"
	"image"
	"image/color"
	"image/png"
	"math"
	"os"
	"path/filepath"
	"testing"
)

func solid(w, h int, c color.NRGBA) *image.NRGBA {
	img := image.NewNRGBA(image.Rect(0, 0, w, h))
	for y := 0; y < h; y++ {
		for x := 0; x < w; x++ {
			img.SetNRGBA(x, y, c)
		}
	}
	return img
}

func savePNG(t *testing.T, path string, img image.Image) {
	t.Helper()
	var buf bytes.Buffer
	if err := png.Encode(&buf, img); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(path, buf.Bytes(), 0o644); err != nil {
		t.Fatal(err)
	}
}

func TestTextureKeepsStraightAlphaAndCropsFrames(t *testing.T) {
	strip := image.NewNRGBA(image.Rect(0, 0, 2, 4))
	strip.SetNRGBA(1, 2, color.NRGBA{0x40, 0x80, 0xFF, 0x80})
	out, err := Texture(strip, 4, 1)
	if err != nil {
		t.Fatal(err)
	}
	if out.Rect.Dx() != 8 || out.Rect.Dy() != 8 {
		t.Fatalf("size %v", out.Rect)
	}
	if got := out.NRGBAAt(4, 3); got != (color.NRGBA{0x40, 0x80, 0xFF, 0x80}) {
		t.Fatalf("pixel %v", got)
	}
	if got := out.NRGBAAt(3, 3); got != (color.NRGBA{}) {
		t.Fatalf("transparent pixel %v", got)
	}
	if whole, err := Texture(strip, 3, -1); err != nil || whole.Rect.Dx() != 6 || whole.Rect.Dy() != 12 {
		t.Fatal("whole strip", err)
	}
	for _, frame := range []int{2, 9} {
		if _, err := Texture(strip, 1, frame); err == nil {
			t.Fatalf("accepted frame %d", frame)
		}
	}
	if _, err := Texture(image.NewNRGBA(image.Rect(0, 0, 3, 4)), 1, 0); err == nil {
		t.Fatal("accepted a strip that isn't whole squares")
	}
	if _, err := Texture(image.NewNRGBA(image.Rect(0, 0, 128, 128)), 128, -1); err != ErrSize {
		t.Fatal("allowed an oversized result", err)
	}
}

func TestReadImageConvertsFormatsExactly(t *testing.T) {
	dir := t.TempDir()
	palette := image.NewPaletted(image.Rect(0, 0, 2, 1), color.Palette{color.NRGBA{1, 2, 3, 4}, color.NRGBA{200, 100, 50, 255}})
	palette.SetColorIndex(1, 0, 1)
	savePNG(t, filepath.Join(dir, "p.png"), palette)
	wide := image.NewNRGBA64(image.Rect(0, 0, 1, 1))
	wide.SetNRGBA64(0, 0, color.NRGBA64{0x1234, 0x5678, 0x9abc, 0x8080})
	savePNG(t, filepath.Join(dir, "w.png"), wide)
	img, err := ReadImage(filepath.Join(dir, "p.png"))
	if err != nil || img.NRGBAAt(0, 0) != (color.NRGBA{1, 2, 3, 4}) || img.NRGBAAt(1, 0) != (color.NRGBA{200, 100, 50, 255}) {
		t.Fatal("paletted", err)
	}
	img, err = ReadImage(filepath.Join(dir, "w.png"))
	if err != nil || img.NRGBAAt(0, 0) != (color.NRGBA{0x12, 0x56, 0x9a, 0x80}) {
		t.Fatal("16-bit", err, img.NRGBAAt(0, 0))
	}
	os.WriteFile(filepath.Join(dir, "bad.png"), []byte("not a picture"), 0o644)
	if _, err := ReadImage(filepath.Join(dir, "bad.png")); err == nil {
		t.Fatal("decoded garbage")
	}
	if _, err := ReadImage(dir); err == nil {
		t.Fatal("read a directory")
	}
}

func TestReadImageRejectsHugeHeadersBeforeDecoding(t *testing.T) {
	// A valid header claiming 9000×1 pixels with no image data.
	var buf bytes.Buffer
	png.Encode(&buf, image.NewGray(image.Rect(0, 0, 9000, 1)))
	path := filepath.Join(t.TempDir(), "wide.png")
	os.WriteFile(path, buf.Bytes()[:33], 0o644)
	if _, err := ReadImage(path); err != ErrSize {
		t.Fatal("expected a size error", err)
	}
}

func TestFlatSceneIsBottomUpWithUniformReverseDepth(t *testing.T) {
	dir := t.TempDir()
	img := image.NewNRGBA(image.Rect(0, 0, 2, 2))
	img.SetNRGBA(0, 0, color.NRGBA{1, 2, 3, 4})
	img.SetNRGBA(1, 1, color.NRGBA{5, 6, 7, 8})
	if err := WriteFlatScene(dir, "input", img, 4); err != nil {
		t.Fatal(err)
	}
	rgba, _ := os.ReadFile(filepath.Join(dir, "input.rgba"))
	want := []byte{0, 0, 0, 0, 5, 6, 7, 8, 1, 2, 3, 4, 0, 0, 0, 0}
	if !bytes.Equal(rgba, want) {
		t.Fatalf("colour %v", rgba)
	}
	depth, _ := os.ReadFile(filepath.Join(dir, "input.depth"))
	if len(depth) != 16 {
		t.Fatalf("depth length %d", len(depth))
	}
	for i := 0; i < 4; i++ {
		if z := math.Float32frombits(binary.LittleEndian.Uint32(depth[4*i:])); z != float32(0.05/4) {
			t.Fatalf("depth %v", z)
		}
	}
	if err := WriteFlatScene(dir, "input", img, 4); err == nil {
		t.Fatal("overwrote existing buffers")
	}
}

func TestContactSheetLayout(t *testing.T) {
	frames := []*image.NRGBA{solid(1000, 100, color.NRGBA{255, 0, 0, 255}), solid(1000, 100, color.NRGBA{0, 0, 255, 255}),
		solid(1000, 100, color.NRGBA{0, 255, 0, 0}), solid(1000, 100, color.NRGBA{255, 255, 255, 255})}
	sheet, err := ContactSheet(frames, []int{0, 5, 10, 15}, 1000, 100)
	if err != nil {
		t.Fatal(err)
	}
	// Half scale, three columns, two rows with label bands.
	if sheet.Rect.Dx() != 1500 || sheet.Rect.Dy() != 2*(50+28) {
		t.Fatalf("sheet %v", sheet.Rect)
	}
	background := color.RGBA{25, 26, 29, 255}
	for _, c := range []struct {
		x, y int
		want color.RGBA
	}{
		{250, 25, color.RGBA{255, 0, 0, 255}}, {750, 25, color.RGBA{0, 0, 255, 255}},
		{1250, 25, background}, {250, 103, color.RGBA{255, 255, 255, 255}}, {700, 120, background},
	} {
		if got := sheet.RGBAAt(c.x, c.y); got != c.want {
			t.Errorf("(%d,%d) = %v, want %v", c.x, c.y, got, c.want)
		}
	}
	white := 0
	for y := 50; y < 78; y++ {
		for x := 0; x < 120; x++ {
			if sheet.RGBAAt(x, y) == (color.RGBA{255, 255, 255, 255}) {
				white++
			}
		}
	}
	if white < 50 {
		t.Fatalf("missing label, %d white pixels", white)
	}
	if _, err := ContactSheet(frames[:1], []int{1, 2}, 1, 1); err == nil {
		t.Fatal("accepted mismatched ticks")
	}
}

func TestWritePNGReplacesLinksWithoutFollowing(t *testing.T) {
	dir := t.TempDir()
	target := filepath.Join(dir, "target")
	os.WriteFile(target, []byte("keep"), 0o644)
	out := filepath.Join(dir, "nested", "out.png")
	os.MkdirAll(filepath.Dir(out), 0o755)
	os.Symlink(target, out)
	if err := WritePNG(out, solid(2, 2, color.NRGBA{1, 2, 3, 255})); err != nil {
		t.Fatal(err)
	}
	if data, _ := os.ReadFile(target); string(data) != "keep" {
		t.Fatal("wrote through a link")
	}
	if info, err := os.Lstat(out); err != nil || !info.Mode().IsRegular() || info.Mode().Perm() != 0o644 {
		t.Fatal("unexpected output", info, err)
	}
	entries, _ := os.ReadDir(filepath.Dir(out))
	if len(entries) != 1 {
		t.Fatalf("left temporary files %v", entries)
	}
}
