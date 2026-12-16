package preview

import (
	"bufio"
	"bytes"
	"encoding/binary"
	"errors"
	"fmt"
	"image"
	"image/color"
	"image/draw"
	_ "image/gif"
	_ "image/jpeg"
	"image/png"
	"io"
	"math"
	"os"
	"path/filepath"
	"strconv"
)

const (
	maxSide   = 8192
	maxPixels = 16 << 20
)

var errSize = errors.New("Image size exceeds 8192 per side or 16 megapixels")

// CheckSize rejects images too large to render or upload to the GPU.
func CheckSize(w, h int) error {
	if w < 1 || h < 1 || w > maxSide || h > maxSide || w*h > maxPixels {
		return errSize
	}
	return nil
}

// decode reads the header first so an oversized image is rejected before its pixels are allocated.
func decode(r io.ReadSeeker) (*image.NRGBA, error) {
	config, _, err := image.DecodeConfig(bufio.NewReader(r))
	if err != nil {
		return nil, err
	}
	if err := CheckSize(config.Width, config.Height); err != nil {
		return nil, err
	}
	if _, err := r.Seek(0, io.SeekStart); err != nil {
		return nil, err
	}
	img, _, err := image.Decode(bufio.NewReader(r))
	if err != nil {
		return nil, err
	}
	return toNRGBA(img), nil
}

// ReadImage decodes a PNG, JPEG or GIF file into straight-alpha pixels.
func ReadImage(path string) (*image.NRGBA, error) {
	f, err := os.Open(path)
	if err != nil {
		return nil, fmt.Errorf("Unreadable image: %s (%w)", path, err)
	}
	defer f.Close()
	if info, err := f.Stat(); err != nil {
		return nil, err
	} else if !info.Mode().IsRegular() {
		return nil, fmt.Errorf("Unreadable image: %s", path)
	}
	img, err := decode(f)
	if errors.Is(err, errSize) {
		return nil, err
	} else if err != nil {
		return nil, fmt.Errorf("Unreadable image: %s (%v)", path, err)
	}
	return img, nil
}

// toNRGBA keeps exact 8-bit straight alpha values, which compositing through image/draw would round.
func toNRGBA(img image.Image) *image.NRGBA {
	b := img.Bounds()
	if n, ok := img.(*image.NRGBA); ok && b.Min == (image.Point{}) {
		return n
	}
	out := image.NewNRGBA(image.Rect(0, 0, b.Dx(), b.Dy()))
	for y := 0; y < b.Dy(); y++ {
		for x := 0; x < b.Dx(); x++ {
			var c color.NRGBA
			if wide, ok := img.(*image.NRGBA64); ok {
				v := wide.NRGBA64At(b.Min.X+x, b.Min.Y+y)
				c = color.NRGBA{uint8(v.R >> 8), uint8(v.G >> 8), uint8(v.B >> 8), uint8(v.A >> 8)}
			} else {
				c = color.NRGBAModel.Convert(img.At(b.Min.X+x, b.Min.Y+y)).(color.NRGBA)
			}
			out.SetNRGBA(x, y, c)
		}
	}
	return out
}

// Texture crops an optional square animation frame and enlarges it by nearest neighbour.
// A negative frame keeps the whole image.
func Texture(src *image.NRGBA, scale, frame int) (*image.NRGBA, error) {
	src = toNRGBA(src)
	w, h := src.Bounds().Dx(), src.Bounds().Dy()
	if err := CheckSize(w, h); err != nil {
		return nil, err
	}
	top := 0
	if frame >= 0 {
		if h%w != 0 || frame >= h/w {
			return nil, fmt.Errorf("Frame outside vertical strip of %dpx squares", w)
		}
		top, h = w*frame, w
	}
	if scale < 1 {
		return nil, fmt.Errorf("invalid scale %d", scale)
	}
	if err := CheckSize(w*scale, h*scale); err != nil {
		return nil, err
	}
	out := image.NewNRGBA(image.Rect(0, 0, w*scale, h*scale))
	for y := 0; y < h*scale; y++ {
		row := src.Pix[(top+y/scale)*src.Stride:]
		dst := out.Pix[y*out.Stride:]
		for x := 0; x < w*scale; x++ {
			copy(dst[4*x:4*x+4], row[4*(x/scale):4*(x/scale)+4])
		}
	}
	return out, nil
}

// WriteFlatScene writes DIR/STEM.rgba and DIR/STEM.depth for the effect worker: bottom-up
// straight-alpha RGBA rows and little-endian float32 reverse-Z depth. The whole image sits
// at the given distance in metres, and zero represents the sky.
func WriteFlatScene(dir, stem string, img *image.NRGBA, meters float64) error {
	w, h := img.Bounds().Dx(), img.Bounds().Dy()
	if err := CheckSize(w, h); err != nil {
		return err
	}
	var z float32
	if meters != 0 {
		z = float32(0.05 / meters)
	}
	depth := make([]byte, 4*w)
	for i := 0; i < w; i++ {
		binary.LittleEndian.PutUint32(depth[4*i:], math.Float32bits(z))
	}
	write := func(ext string, row func(y int) []byte) error {
		f, err := os.OpenFile(filepath.Join(dir, stem+ext), os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0o600)
		if err != nil {
			return err
		}
		out := bufio.NewWriter(f)
		for y := h - 1; y >= 0 && err == nil; y-- {
			_, err = out.Write(row(y))
		}
		if err == nil {
			err = out.Flush()
		}
		if closeErr := f.Close(); err == nil {
			err = closeErr
		}
		return err
	}
	err := write(".rgba", func(y int) []byte {
		start := img.PixOffset(img.Rect.Min.X, img.Rect.Min.Y+y)
		return img.Pix[start : start+4*w]
	})
	if err != nil {
		return err
	}
	return write(".depth", func(int) []byte { return depth })
}

// ContactSheet lays out frames three per row, scaled to fit 500×360, each labelled with its tick.
func ContactSheet(frames []*image.NRGBA, ticks []int, w, h int) (*image.RGBA, error) {
	if len(frames) == 0 || len(frames) != len(ticks) {
		return nil, errors.New("contact sheet needs one frame per tick")
	}
	columns := min(3, len(ticks))
	rows := (len(ticks) + columns - 1) / columns
	factor := math.Min(1, math.Min(500/float64(w), 360/float64(h)))
	width := max(1, int(math.Round(float64(w)*factor)))
	height := max(1, int(math.Round(float64(h)*factor)))
	sheet := image.NewRGBA(image.Rect(0, 0, columns*width, rows*(height+28)))
	draw.Draw(sheet, sheet.Bounds(), image.NewUniform(color.RGBA{25, 26, 29, 255}), image.Point{}, draw.Src)
	for i, frame := range frames {
		x, y := i%columns*width, i/columns*(height+28)
		scaleOver(sheet, image.Rect(x, y, x+width, y+height), frame)
		label(sheet, x+9, y+height+19, "tick "+strconv.Itoa(ticks[i]))
	}
	return sheet, nil
}

// scaleOver draws src bilinearly resampled into the opaque rectangle r of dst, source over.
func scaleOver(dst *image.RGBA, r image.Rectangle, src *image.NRGBA) {
	src = toNRGBA(src)
	sw, sh := src.Bounds().Dx(), src.Bounds().Dy()
	at := func(x, y int) [4]float64 {
		p := src.Pix[y*src.Stride+4*x:]
		a := float64(p[3]) / 255
		return [4]float64{float64(p[0]) * a, float64(p[1]) * a, float64(p[2]) * a, a}
	}
	for dy := 0; dy < r.Dy(); dy++ {
		fy := math.Max(0, (float64(dy)+0.5)*float64(sh)/float64(r.Dy())-0.5)
		y0 := min(int(fy), sh-1)
		y1, ty := min(y0+1, sh-1), fy-float64(y0)
		for dx := 0; dx < r.Dx(); dx++ {
			fx := math.Max(0, (float64(dx)+0.5)*float64(sw)/float64(r.Dx())-0.5)
			x0 := min(int(fx), sw-1)
			x1, tx := min(x0+1, sw-1), fx-float64(x0)
			a, b, c, d := at(x0, y0), at(x1, y0), at(x0, y1), at(x1, y1)
			o := dst.PixOffset(r.Min.X+dx, r.Min.Y+dy)
			alpha := lerp(lerp(a[3], b[3], tx), lerp(c[3], d[3], tx), ty)
			for k := 0; k < 3; k++ {
				v := lerp(lerp(a[k], b[k], tx), lerp(c[k], d[k], tx), ty)
				dst.Pix[o+k] = uint8(math.Round(math.Min(255, v+float64(dst.Pix[o+k])*(1-alpha))))
			}
			dst.Pix[o+3] = 255
		}
	}
}

func lerp(a, b, t float64) float64 { return a + (b-a)*t }

// glyphs is a 5×7 bitmap font covering contact sheet labels.
var glyphs = map[rune][7]string{
	'0': {"01110", "10001", "10011", "10101", "11001", "10001", "01110"},
	'1': {"00100", "01100", "00100", "00100", "00100", "00100", "01110"},
	'2': {"01110", "10001", "00001", "00010", "00100", "01000", "11111"},
	'3': {"11110", "00001", "00001", "01110", "00001", "00001", "11110"},
	'4': {"00010", "00110", "01010", "10010", "11111", "00010", "00010"},
	'5': {"11111", "10000", "11110", "00001", "00001", "10001", "01110"},
	'6': {"00110", "01000", "10000", "11110", "10001", "10001", "01110"},
	'7': {"11111", "00001", "00010", "00100", "01000", "01000", "01000"},
	'8': {"01110", "10001", "10001", "01110", "10001", "10001", "01110"},
	'9': {"01110", "10001", "10001", "01111", "00001", "00010", "01100"},
	't': {"01000", "01000", "11110", "01000", "01000", "01001", "00110"},
	'i': {"00100", "00000", "01100", "00100", "00100", "00100", "01110"},
	'c': {"00000", "00000", "01110", "10000", "10000", "10001", "01110"},
	'k': {"10000", "10000", "10010", "10100", "11000", "10100", "10010"},
}

// label draws white text at twice the font size with its baseline at y.
func label(dst *image.RGBA, x, y int, text string) {
	const scale = 2
	for _, r := range text {
		if g, ok := glyphs[r]; ok {
			for row, bits := range g {
				for col, bit := range bits {
					if bit == '1' {
						px := x + col*scale
						py := y - (7-row)*scale
						draw.Draw(dst, image.Rect(px, py, px+scale, py+scale), image.White, image.Point{}, draw.Src)
					}
				}
			}
		}
		x += 6 * scale
	}
}

// EncodePNG returns the PNG encoding of img.
func EncodePNG(img image.Image) ([]byte, error) {
	var buf bytes.Buffer
	err := png.Encode(&buf, img)
	return buf.Bytes(), err
}

// WritePNG replaces path atomically, creating its parent directories. An existing link at
// path is replaced rather than followed.
func WritePNG(path string, img image.Image) error {
	data, err := EncodePNG(img)
	if err != nil {
		return err
	}
	dir := filepath.Dir(path)
	if err := os.MkdirAll(dir, 0o755); err != nil {
		return err
	}
	f, err := os.CreateTemp(dir, ".preview-*.png")
	if err != nil {
		return err
	}
	defer os.Remove(f.Name())
	_, err = f.Write(data)
	if err == nil {
		err = f.Chmod(0o644)
	}
	if closeErr := f.Close(); err == nil {
		err = closeErr
	}
	if err != nil {
		return err
	}
	return os.Rename(f.Name(), path)
}
