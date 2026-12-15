package main

import (
	"bytes"
	"context"
	"fmt"
	"image/png"
	"io"
	"math"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"time"
)

// nonblank checks a PNG for a plausible rendered frame rather than a flat
// fill, a fully transparent buffer or a truncated file.
func nonblank(path string, minW, minH int) (string, error) {
	f, err := os.Open(path)
	if err != nil {
		return "", err
	}
	defer f.Close()
	img, err := png.Decode(f)
	if err != nil {
		return "", fmt.Errorf("%s: %w", filepath.Base(path), err)
	}
	b := img.Bounds()
	if b.Dx() < minW || b.Dy() < minH {
		return "", fmt.Errorf("%s is %dx%d, expected at least %dx%d", filepath.Base(path), b.Dx(), b.Dy(), minW, minH)
	}
	step := max(1, int(math.Sqrt(float64(b.Dx()*b.Dy())/40000)))
	colors := map[uint32]bool{}
	var n, sum, sq, opaque float64
	for y := b.Min.Y; y < b.Max.Y; y += step {
		for x := b.Min.X; x < b.Max.X; x += step {
			cr, cg, cb, ca := img.At(x, y).RGBA()
			colors[(cr>>11)<<10|(cg>>11)<<5|cb>>11] = true
			l := (0.2126*float64(cr) + 0.7152*float64(cg) + 0.0722*float64(cb)) / 257
			sum += l
			sq += l * l
			n++
			if ca > 0x8000 {
				opaque++
			}
		}
	}
	mean := sum / n
	std := math.Sqrt(math.Max(0, sq/n-mean*mean))
	detail := fmt.Sprintf("%dx%d, %d colours, luma %.0f±%.1f", b.Dx(), b.Dy(), len(colors), mean, std)
	if opaque/n < 0.5 {
		return detail, fmt.Errorf("%s is mostly transparent (%s)", filepath.Base(path), detail)
	}
	if len(colors) < 8 || std < 3 {
		return detail, fmt.Errorf("%s looks blank (%s)", filepath.Base(path), detail)
	}
	return detail, nil
}

func (r *runner) screenshot(name string) (string, error) {
	path := filepath.Join(r.out, name+".png")
	o, err := r.call("screenshot", path)
	if err != nil {
		return "", err
	}
	if got := str(o, "path"); got != path {
		return "", fmt.Errorf("screenshot reported path %q, expected %q", got, path)
	}
	r.artifact(path)
	return nonblank(path, 320, 180)
}

// ffmpeg mirrors the CLI's lookup order.
func (r *runner) ffmpeg() string {
	if override := os.Getenv("AGENT_MINECRAFT_FFMPEG"); strings.TrimSpace(override) != "" {
		path, _ := filepath.Abs(override)
		return path
	}
	cached := filepath.Join(r.root, ".runtime", "bin", "ffmpeg")
	if info, err := os.Stat(cached); err == nil && !info.IsDir() && info.Mode()&0o111 != 0 {
		return cached
	}
	if p, err := exec.LookPath("ffmpeg"); err == nil {
		return p
	}
	return ""
}

func (r *runner) decode(video string) error {
	bin := r.ffmpeg()
	if bin == "" {
		return nil
	}
	ctx, cancel := context.WithTimeout(r.ctx, 60*time.Second)
	defer cancel()
	out, err := exec.CommandContext(ctx, bin, "-nostdin", "-v", "error", "-i", video, "-f", "null", "-").CombinedOutput()
	if err != nil || len(bytes.TrimSpace(out)) > 0 {
		return fmt.Errorf("%s does not decode cleanly: %v %s", filepath.Base(video), err, truncate(out, 300))
	}
	return nil
}

// clip records while during runs, then checks the video and contact sheet.
func (r *runner) clip(name string, during func() error) (string, error) {
	path := filepath.Join(r.out, name+".mp4")
	started, err := r.call("record", "start", path, "--fps", "30", "--contact-sheet")
	if err != nil {
		return "", err
	}
	r.recording = true
	if w, _ := num(started, "width"); w <= 0 {
		err = fmt.Errorf("record start reported no frame size: %v", started)
	}
	if err == nil {
		_, err = r.refuse(r.own("record", "start", filepath.Join(r.out, name+"-second.mp4")), "Already recording")
		if err != nil {
			err = fmt.Errorf("second record start: %w", err)
		}
	}
	if err == nil {
		err = during()
	}
	stopped, stopErr := r.call("record", "stop")
	if stopErr == nil {
		r.recording = false
	}
	if err != nil {
		return "", err
	}
	if stopErr != nil {
		return "", stopErr
	}
	r.artifact(path)
	frames, _ := num(stopped, "frames")
	captured, _ := num(stopped, "capturedFrames")
	duration, _ := num(stopped, "durationSeconds")
	sheet := str(stopped, "contactSheet")
	thumbs, _ := num(stopped, "thumbnails")
	if str(stopped, "path") != path {
		return "", fmt.Errorf("record stop reported path %q", str(stopped, "path"))
	}
	if frames < 10 || captured < 1 || duration <= 0 {
		return "", fmt.Errorf("record stop reported %v frames, %v captured, %vs", frames, captured, duration)
	}
	info, err := os.Stat(path)
	if err != nil || info.Size() < 1024 {
		return "", fmt.Errorf("video missing or tiny: %v", err)
	}
	head := make([]byte, 12)
	if f, err := os.Open(path); err == nil {
		io.ReadFull(f, head)
		f.Close()
	}
	if string(head[4:8]) != "ftyp" {
		return "", fmt.Errorf("%s has no MP4 header", filepath.Base(path))
	}
	if err := r.decode(path); err != nil {
		return "", err
	}
	if sheet == "" || thumbs < 1 {
		return "", fmt.Errorf("record stop reported contact sheet %q with %v thumbnails", sheet, thumbs)
	}
	r.artifact(sheet)
	sheetDetail, err := nonblank(sheet, 64, 64)
	if err != nil {
		return "", err
	}
	return fmt.Sprintf("%.0f frames (%.0f captured), %.1fs, %d KiB, sheet %.0f thumbs %s",
		frames, captured, duration, info.Size()/1024, thumbs, sheetDetail), nil
}
