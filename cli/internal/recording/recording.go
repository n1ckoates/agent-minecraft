// Package recording validates record commands, moves finished videos out of
// the private session directory and builds contact sheets with FFmpeg.
package recording

import (
	"context"
	"errors"
	"fmt"
	"image"
	"image/color"
	"image/png"
	"io"
	"math"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
	"syscall"
	"time"
)

const recordUsage = "usage: record start FILE.mp4|FILE.webm [--fps 1-60] [--contact-sheet] | record stop"

// FFmpeg returns the FFmpeg executable: AGENT_MINECRAFT_FFMPEG, then the
// cached runtime copy, then whatever "ffmpeg" resolves to on PATH.
func FFmpeg(root string) string {
	if override := os.Getenv("AGENT_MINECRAFT_FFMPEG"); strings.TrimSpace(override) != "" {
		if abs, err := filepath.Abs(override); err == nil {
			return abs
		}
		return override
	}
	cached := filepath.Join(root, ".runtime", "bin", "ffmpeg")
	if info, err := os.Stat(cached); err == nil && !info.IsDir() && info.Mode()&0o111 != 0 {
		return cached
	}
	return "ffmpeg"
}

// Command holds the recording parameters sent to the client.
type Command struct {
	Action, Path, FPS string
	ContactSheet      bool
}

// Args validates a record command and returns the request for the
// client. Starting also checks that FFmpeg runs, because
// the client depends on it for the whole recording.
func Args(args []string, root string) (Command, error) {
	if len(args) == 2 && args[0] == "record" && args[1] == "stop" {
		return Command{Action: "stop"}, nil
	}
	if len(args) < 3 || args[0] != "record" || args[1] != "start" {
		return Command{}, errors.New(recordUsage)
	}
	output, err := filepath.Abs(args[2])
	if err != nil {
		return Command{}, err
	}
	if !strings.HasSuffix(output, ".mp4") && !strings.HasSuffix(output, ".webm") {
		return Command{}, errors.New("expected .mp4 or .webm")
	}
	fps, sheet := 30, false
	for i := 3; i < len(args); i++ {
		switch args[i] {
		case "--fps":
			i++
			if i == len(args) {
				return Command{}, errors.New("missing FPS")
			}
			fps, err = strconv.Atoi(args[i])
			if err != nil {
				return Command{}, fmt.Errorf("invalid FPS %q", args[i])
			}
			if fps < 1 || fps > 60 {
				return Command{}, errors.New("FPS must be 1–60")
			}
		case "--contact-sheet":
			sheet = true
		default:
			return Command{}, errors.New(recordUsage)
		}
	}

	if err := os.MkdirAll(filepath.Dir(output), 0o755); err != nil {
		return Command{}, err
	}
	if info, err := os.Stat(output); err == nil && info.IsDir() {
		return Command{}, errors.New("destination is a directory")
	}
	binary := FFmpeg(root)
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	if err := exec.CommandContext(ctx, binary, "-version").Run(); err != nil {
		return Command{}, fmt.Errorf("cannot run %s. Set AGENT_MINECRAFT_FFMPEG to a working executable before launch", binary)
	}
	return Command{Action: "start", Path: output, FPS: strconv.Itoa(fps), ContactSheet: sheet}, nil
}

var recordingFile = regexp.MustCompile(`^video-[0-9]+[.](mp4|webm)$`)

// Finish moves the client's finished video from the private session
// directory to the requested destination and optionally adds a contact sheet.
// It rewrites result in place: "file" is removed, and "contactSheet" becomes
// the PNG path (with "thumbnails") or is dropped when no sheet was requested.
func Finish(result map[string]any, sessionDir, root string) error {
	dest, _ := result["path"].(string)
	file, _ := result["file"].(string)
	delete(result, "file")
	if !recordingFile.MatchString(file) || !filepath.IsAbs(dest) ||
		!strings.HasSuffix(dest, filepath.Ext(file)) {
		return errors.New("unexpected recording path")
	}
	if err := MoveFile(filepath.Join(sessionDir, file), dest); err != nil {
		return err
	}
	wantSheet, ok := result["contactSheet"].(bool)
	delete(result, "contactSheet")
	if !ok {
		return errors.New("recording reply is missing contactSheet")
	}
	if !wantSheet {
		return nil
	}
	fps, _ := result["fps"].(float64)
	sheet := strings.TrimSuffix(dest, filepath.Ext(dest)) + "-contact.png"
	count, err := generateContactSheet(FFmpeg(root), dest, sheet, int(fps))
	if err != nil {
		return fmt.Errorf("video saved to %s but contact sheet failed: %w", dest, err)
	}
	result["contactSheet"] = sheet
	result["thumbnails"] = count
	return nil
}

// MoveFile renames, replacing any existing file, and copies when the session
// and destination are on different filesystems.
func MoveFile(from, to string) error {
	err := os.Rename(from, to)
	if err == nil || !errors.Is(err, syscall.EXDEV) {
		return err
	}
	in, err := os.Open(from)
	if err != nil {
		return err
	}
	defer in.Close()
	tmp, err := os.CreateTemp(filepath.Dir(to), ".recording-*")
	if err != nil {
		return err
	}
	defer os.Remove(tmp.Name())
	if _, err := io.Copy(tmp, in); err != nil {
		tmp.Close()
		return err
	}
	if err := tmp.Close(); err != nil {
		return err
	}
	if err := os.Rename(tmp.Name(), to); err != nil {
		return err
	}
	return os.Remove(from)
}

const (
	tileW, tileH  = 320, 180
	maxTiles      = 18
	captionHeight = 24
)

type sheetTile struct {
	time   float64
	pixels []byte // RGB24, tileW×tileH
}

// contactSheet selects representative frames with bounded memory, even for
// long clips.
type contactSheet struct {
	tiles []sheetTile
}

func generateContactSheet(binary, video, output string, fps int) (int, error) {
	rate := min(fps, 8)
	if rate < 1 {
		return 0, fmt.Errorf("invalid recording FPS %d", fps)
	}
	cmd := exec.Command(binary,
		"-nostdin", "-loglevel", "error", "-i", video,
		"-vf", fmt.Sprintf("fps=%d:round=up,scale=%d:%d:force_original_aspect_ratio=decrease,pad=%d:%d:(ow-iw)/2:(oh-ih)/2",
			rate, tileW, tileH, tileW, tileH),
		"-an", "-f", "rawvideo", "-pix_fmt", "rgb24", "pipe:1")
	cmd.Stderr = os.Stderr
	stdout, err := cmd.StdoutPipe()
	if err != nil {
		return 0, err
	}
	if err := cmd.Start(); err != nil {
		return 0, err
	}
	fail := func(err error) (int, error) {
		cmd.Process.Kill()
		cmd.Wait()
		return 0, err
	}
	var sheet contactSheet
	frame := make([]byte, tileW*tileH*3)
	for i := 0; ; i++ {
		_, err := io.ReadFull(stdout, frame)
		if err == io.EOF {
			break
		}
		if err == io.ErrUnexpectedEOF {
			return fail(errors.New("partial video frame"))
		}
		if err != nil {
			return fail(err)
		}
		sheet.accept(float64(i)/float64(rate), frame)
	}
	if err := cmd.Wait(); err != nil || len(sheet.tiles) == 0 {
		return 0, errors.New("no decoded frames")
	}
	if err := sheet.write(output); err != nil {
		return 0, err
	}
	return len(sheet.tiles), nil
}

func (s *contactSheet) accept(t float64, pixels []byte) {
	if n := len(s.tiles); n > 0 && frameDifference(s.tiles[n-1].pixels, pixels) < 0.05 {
		return
	}
	s.tiles = append(s.tiles, sheetTile{t, append([]byte(nil), pixels...)})
	if len(s.tiles) <= maxTiles {
		return
	}
	// Preserve the opening and latest images, prune the most redundant neighbor.
	smallest, remove := math.Inf(1), 1
	for i := 1; i < len(s.tiles)-1; i++ {
		left, mid, right := s.tiles[i-1], s.tiles[i], s.tiles[i+1]
		score := min(frameDifference(left.pixels, mid.pixels), frameDifference(mid.pixels, right.pixels)) *
			math.Sqrt(right.time-left.time)
		if score < smallest {
			smallest, remove = score, i
		}
	}
	s.tiles = append(s.tiles[:remove], s.tiles[remove+1:]...)
}

// frameDifference samples every 11th pixel and returns the changed fraction.
func frameDifference(a, b []byte) float64 {
	changed, total := 0, 0
	for i := 0; i+2 < len(a); i += 3 * 11 {
		total++
		delta := 0
		for c := i; c < i+3; c++ {
			d := int(a[c]) - int(b[c])
			delta = max(delta, d, -d)
		}
		// A short title or HUD message can be the entire event on an otherwise still frame.
		if delta >= 24 {
			if delta >= 120 {
				changed += 9
			} else {
				changed++
			}
		}
	}
	if total == 0 {
		return 0
	}
	return min(1, float64(changed)/float64(total))
}

func (s *contactSheet) write(out string) error {
	columns := min(3, len(s.tiles))
	rows := (len(s.tiles) + columns - 1) / columns
	img := image.NewRGBA(image.Rect(0, 0, columns*tileW, rows*(tileH+captionHeight)))
	background := color.RGBA{22, 24, 29, 255}
	for i := 0; i < len(img.Pix); i += 4 {
		img.Pix[i], img.Pix[i+1], img.Pix[i+2], img.Pix[i+3] = background.R, background.G, background.B, 255
	}
	for i, t := range s.tiles {
		x, y := i%columns*tileW, i/columns*(tileH+captionHeight)
		for row := 0; row < tileH; row++ {
			dst := img.Pix[img.PixOffset(x, y+row):]
			src := t.pixels[row*tileW*3:]
			for col := 0; col < tileW; col++ {
				dst[col*4], dst[col*4+1], dst[col*4+2] = src[col*3], src[col*3+1], src[col*3+2]
			}
		}
		label := fmt.Sprintf("%02d:%06.3f", int(t.time/60), math.Mod(t.time, 60))
		drawLabel(img, x+9, y+tileH+17, label)
	}
	f, err := os.Create(out)
	if err != nil {
		return err
	}
	if err := png.Encode(f, img); err != nil {
		f.Close()
		return err
	}
	return f.Close()
}

// labelGlyphs is a 5×7 bitmap font covering timestamp characters.
var labelGlyphs = map[rune][7]string{
	'0': {".###.", "#...#", "#..##", "#.#.#", "##..#", "#...#", ".###."},
	'1': {"..#..", ".##..", "..#..", "..#..", "..#..", "..#..", ".###."},
	'2': {".###.", "#...#", "....#", "...#.", "..#..", ".#...", "#####"},
	'3': {"#####", "...#.", "..#..", "...#.", "....#", "#...#", ".###."},
	'4': {"...#.", "..##.", ".#.#.", "#..#.", "#####", "...#.", "...#."},
	'5': {"#####", "#....", "####.", "....#", "....#", "#...#", ".###."},
	'6': {"..##.", ".#...", "#....", "####.", "#...#", "#...#", ".###."},
	'7': {"#####", "....#", "...#.", "..#..", ".#...", ".#...", ".#..."},
	'8': {".###.", "#...#", "#...#", ".###.", "#...#", "#...#", ".###."},
	'9': {".###.", "#...#", "#...#", ".####", "....#", "...#.", ".##.."},
	':': {".....", "..#..", "..#..", ".....", "..#..", "..#..", "....."},
	'.': {".....", ".....", ".....", ".....", ".....", ".##..", ".##.."},
}

// drawLabel draws white text at 2× scale with its baseline at y.
func drawLabel(img *image.RGBA, x, baseline int, text string) {
	const scale = 2
	white := color.RGBA{255, 255, 255, 255}
	top := baseline - 7*scale
	for _, r := range text {
		glyph := labelGlyphs[r]
		for gy, line := range glyph {
			for gx, bit := range line {
				if bit != '#' {
					continue
				}
				for dy := 0; dy < scale; dy++ {
					for dx := 0; dx < scale; dx++ {
						img.SetRGBA(x+gx*scale+dx, top+gy*scale+dy, white)
					}
				}
			}
		}
		x += 6 * scale
	}
}
