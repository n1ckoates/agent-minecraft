package world

import (
	"bufio"
	"encoding/binary"
	"errors"
	"fmt"
	"image"
	"image/png"
	"math"
	"os"
	"runtime"
	"sync"
	"sync/atomic"
	"time"
)

const near = float32(.05)

// Check reports a view value out of range.
func Check(v View) error {
	finite := !math.IsNaN(v.X) && !math.IsInf(v.X, 0) && !math.IsNaN(v.Y) && !math.IsInf(v.Y, 0) &&
		!math.IsNaN(v.Z) && !math.IsInf(v.Z, 0) && !math.IsNaN(v.Yaw) && !math.IsInf(v.Yaw, 0) &&
		!math.IsNaN(v.Pitch) && !math.IsInf(v.Pitch, 0)
	if !finite || v.Width < 1 || v.Height < 1 || v.Width > math.MaxInt32 || v.Height > math.MaxInt32 ||
		int64(v.Width)*int64(v.Height) > (math.MaxInt32-8)/3 || v.Samples < 1 || v.Samples > 64 ||
		!(v.FOV > 0 && v.FOV < 180) || !(v.Distance > 0) || math.IsInf(v.Distance, 1) || !(v.Brightness >= 0 && v.Brightness <= 1) {
		return fmt.Errorf("a view value is out of range: %+v", v)
	}
	return nil
}

// Render draws a view of a loaded scene to a PNG at output. When sceneBase is not empty, bottom-up
// colour and reverse-Z depth also go to sceneBase+".rgba" and sceneBase+".depth". The scene holds
// the blocks within the distance of the eye it was loaded for, so a different eye or distance
// needs its own scene to match a single render.
func Render(scene *Scene, view View, output, sceneBase string) error {
	if scene == nil {
		return errors.New("no scene to render")
	}
	if err := Check(view); err != nil {
		return err
	}
	began := time.Now()
	w, h := view.Width, view.Height
	picture := image.NewRGBA(image.Rect(0, 0, w, h))
	var depths []float32
	if sceneBase != "" {
		depths = make([]float32, w*h)
	}
	if err := draw(scene, view, picture.Pix, depths); err != nil {
		return err
	}
	if err := writePNG(output, picture); err != nil {
		return err
	}
	if sceneBase != "" {
		if err := writeScene(sceneBase, picture.Pix, depths, w, h); err != nil {
			return err
		}
	}
	fmt.Fprintf(Log, "preview: rendered in %.1fs\n", time.Since(began).Seconds())
	return nil
}

func draw(scene *Scene, view View, rgba []byte, depths []float32) (err error) {
	threads := min(runtime.GOMAXPROCS(0), view.Height)
	var row atomic.Int64
	var failure sync.Once
	var group sync.WaitGroup
	camera := newCamera(view)
	for range threads {
		group.Add(1)
		go func() {
			defer group.Done()
			defer func() {
				if r := recover(); r != nil {
					failure.Do(func() { err = fmt.Errorf("render failed: %v", r) })
					row.Store(int64(view.Height)) // the rest of the frame is not wanted
				}
			}()
			tracer := newTracer(scene, view)
			for y := int(row.Add(1) - 1); y < view.Height; y = int(row.Add(1) - 1) {
				camera.drawRow(tracer, y, rgba, depths)
			}
		}()
	}
	group.Wait()
	return err
}

type camera struct {
	w, h, aa           int
	fx, fy, fz, rx, rz float32
	ux, uy, uz, scale  float32
}

func newCamera(view View) *camera {
	const radians = 0.017453292519943295 // Java's Math.toRadians factor
	yaw, pitch := view.Yaw*radians, view.Pitch*radians
	c := &camera{w: view.Width, h: view.Height, aa: view.Samples}
	c.fx, c.fy, c.fz = float32(-math.Sin(yaw)*math.Cos(pitch)), float32(-math.Sin(pitch)), float32(math.Cos(yaw)*math.Cos(pitch))
	c.rx, c.rz = float32(-math.Cos(yaw)), float32(-math.Sin(yaw))
	c.ux, c.uy, c.uz = -c.rz*c.fy, float32(c.rz*c.fx)-float32(c.rx*c.fz), c.rx*c.fy
	c.scale = float32(math.Tan(view.FOV * radians / 2))
	return c
}

func (c *camera) drawRow(tracer *tracer, y int, rgba []byte, depths []float32) {
	w, h, aa := c.w, c.h, c.aa
	count := aa * aa
	fw, fh, faa := float32(w), float32(h), float32(aa)
	for x := 0; x < w; x++ {
		var red, green, blue float32
		for s := 0; s < count; s++ {
			px := (float32(2*(float32(x)+(float32(s%aa)+.5)/faa)) - fw) / fh * c.scale
			py := (1 - 2*(float32(y)+(float32(s/aa)+.5)/faa)/fh) * c.scale
			dx := c.fx + float32(c.rx*px) + float32(c.ux*py)
			dy := c.fy + float32(c.uy*py)
			dz := c.fz + float32(c.rz*px) + float32(c.uz*py)
			inverse := 1 / float32(math.Sqrt(float64(float32(dx*dx)+float32(dy*dy)+float32(dz*dz))))
			dx *= inverse
			dy *= inverse
			dz *= inverse
			tracer.trace(dx, dy, dz)
			if depths != nil && s == count/2 && tracer.distance > 0 {
				depths[(h-1-y)*w+x] = min(1, near/(tracer.distance*(float32(dx*c.fx)+float32(dy*c.fy)+float32(dz*c.fz))))
			}
			red += min(tracer.red, 1)
			green += min(tracer.green, 1)
			blue += min(tracer.blue, 1)
		}
		at := (y*w + x) * 4
		n := float32(count)
		rgba[at] = byte(javaRound(red / n * 255))
		rgba[at+1] = byte(javaRound(green / n * 255))
		rgba[at+2] = byte(javaRound(blue / n * 255))
		rgba[at+3] = 255
	}
}

// javaRound follows Java's Math.round(float): floor(v + 1/2), saturating, with NaN as 0.
func javaRound(v float32) int32 {
	r := math.Floor(float64(v) + .5)
	switch {
	case r != r:
		return 0
	case r >= math.MaxInt32:
		return math.MaxInt32
	case r <= math.MinInt32:
		return math.MinInt32
	}
	return int32(r)
}

func writePNG(path string, picture *image.RGBA) error {
	file, err := os.Create(path)
	if err != nil {
		return err
	}
	out := bufio.NewWriterSize(file, 1<<16)
	err = png.Encode(out, picture)
	if err == nil {
		err = out.Flush()
	}
	if closeErr := file.Close(); err == nil {
		err = closeErr
	}
	return err
}

// writeScene stores bottom-up colour and reverse-Z depth, the buffers EffectLab consumes, like the client.
func writeScene(base string, rgba []byte, depths []float32, w, h int) error {
	line := make([]byte, w*4)
	err := writeFile(base+".depth", func(out *bufio.Writer) error {
		for y := 0; y < h; y++ {
			for x, d := range depths[y*w : y*w+w] {
				binary.LittleEndian.PutUint32(line[x*4:], math.Float32bits(d))
			}
			if _, err := out.Write(line); err != nil {
				return err
			}
		}
		return nil
	})
	if err != nil {
		return err
	}
	return writeFile(base+".rgba", func(out *bufio.Writer) error {
		for y := h - 1; y >= 0; y-- {
			if _, err := out.Write(rgba[y*w*4 : y*w*4+w*4]); err != nil {
				return err
			}
		}
		return nil
	})
}

func writeFile(path string, write func(*bufio.Writer) error) error {
	file, err := os.Create(path)
	if err != nil {
		return err
	}
	out := bufio.NewWriterSize(file, 1<<16)
	err = write(out)
	if err == nil {
		err = out.Flush()
	}
	if closeErr := file.Close(); err == nil {
		err = closeErr
	}
	return err
}
