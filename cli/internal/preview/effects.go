package preview

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"image"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strconv"
	"strings"
	"time"
)

const (
	workerClass = "com.nickoates.agentminecraft.preview.EffectLab"
	// WorkerTimeout bounds one GPU worker, including game bootstrap and shader compilation.
	WorkerTimeout = 180 * time.Second
	// CheckChain asks the worker to validate the pack and compile its post effects.
	CheckChain = "check"
)

// EffectJob describes one run of the isolated EffectLab GPU worker. Dir is a private scratch
// directory. For a render it holds input.rgba and input.depth, plus changed.rgba and
// changed.depth when Swap is at least zero, as written by WriteFlatScene or a renderer using
// the same layout. The worker writes TICK.png for each tick, info.json and worker.log there.
type EffectJob struct {
	Java      string // java executable
	Classpath string // preview.jar followed by the ordered vanilla classpath
	ClientJar string // verified vanilla client JAR
	Pack      string // absolute pack directory or ZIP, or empty for vanilla only
	Backend   string // vulkan or opengl
	Dir       string
	Chain     string // comma-separated qualified post effect IDs, or CheckChain
	Width     int
	Height    int
	Ticks     []int // increasing game ticks to capture, empty for a check
	Start     int   // game time of tick 0
	Swap      int   // tick from which the changed scene replaces the input, or -1
	Timeout   time.Duration
}

// EffectInfo is the worker's report.
type EffectInfo struct {
	// Effects lists the post effect IDs the worker loaded.
	Effects json.RawMessage
	// Raw is the complete info.json, which for a check also counts items and models and lists warnings.
	Raw json.RawMessage
}

// Backends lists the worker's graphics backends, default first.
var Backends = []string{"vulkan", "opengl"}

// command builds the worker invocation. The GPU backend must own the JVM's main thread on macOS.
func (j EffectJob) command(goos string) []string {
	args := []string{j.Java}
	if goos == "darwin" {
		args = append(args, "-XstartOnFirstThread")
	}
	pack := j.Pack
	if pack == "" {
		pack = "-"
	}
	ticks := make([]string, len(j.Ticks))
	for i, t := range j.Ticks {
		ticks[i] = strconv.Itoa(t)
	}
	return append(args,
		"-Dapple.awt.UIElement=true",
		"--enable-native-access=ALL-UNNAMED",
		"-cp", j.Classpath,
		workerClass,
		j.Backend, j.ClientJar, pack, j.Chain,
		strconv.Itoa(j.Width), strconv.Itoa(j.Height),
		strings.Join(ticks, ","), strconv.Itoa(j.Start), strconv.Itoa(j.Swap))
}

func (j EffectJob) validate() error {
	switch {
	case !filepath.IsAbs(j.Dir):
		return fmt.Errorf("effect directory must be absolute: %s", j.Dir)
	case j.Pack != "" && !filepath.IsAbs(j.Pack):
		return fmt.Errorf("pack path must be absolute: %s", j.Pack)
	case j.Backend != Backends[0] && j.Backend != Backends[1]:
		return fmt.Errorf("Invalid --backend: %s", j.Backend)
	case j.Chain == "" || strings.ContainsAny(j.Chain, " \t\n"):
		return errors.New("missing effect IDs")
	case j.Chain == CheckChain:
		return nil
	}
	if err := CheckSize(j.Width, j.Height); err != nil {
		return err
	}
	if err := checkTicks(j.Ticks); err != nil {
		return err
	}
	if j.Swap > j.Ticks[len(j.Ticks)-1] {
		return errors.New("--at must be within the requested timeline")
	}
	return nil
}

// RunEffects starts the EffectLab worker in job.Dir with its own log, and waits for it. Game
// bootstrap, the GPU device and any crash stay in that process. Cancelling ctx kills it.
func RunEffects(ctx context.Context, job EffectJob) (EffectInfo, error) {
	if err := job.validate(); err != nil {
		return EffectInfo{}, err
	}
	timeout := job.Timeout
	if timeout <= 0 {
		timeout = WorkerTimeout
	}
	log, err := os.OpenFile(filepath.Join(job.Dir, "worker.log"), os.O_WRONLY|os.O_CREATE|os.O_TRUNC, 0o600)
	if err != nil {
		return EffectInfo{}, err
	}
	defer log.Close()
	run, cancel := context.WithTimeout(ctx, timeout)
	defer cancel()
	argv := job.command(runtime.GOOS)
	cmd := exec.CommandContext(run, argv[0], argv[1:]...)
	cmd.Dir = job.Dir
	cmd.Env = append(os.Environ(), "SDL_MAC_BACKGROUND_APP=1")
	cmd.Stdout = log
	cmd.Stderr = log
	cmd.WaitDelay = 5 * time.Second
	err = cmd.Run()
	if ctx.Err() != nil {
		return EffectInfo{}, fmt.Errorf("shader worker stopped: %w", ctx.Err())
	}
	if errors.Is(run.Err(), context.DeadlineExceeded) {
		return EffectInfo{}, errors.New("Shader worker timed out")
	}
	details := filepath.Join(job.Dir, "info.json")
	info, statErr := os.Lstat(details)
	if err != nil || statErr != nil || !info.Mode().IsRegular() {
		var exit *exec.ExitError
		if err != nil && !errors.As(err, &exit) {
			return EffectInfo{}, fmt.Errorf("Shader worker failed (%s): %w", job.Backend, err)
		}
		return EffectInfo{}, fmt.Errorf("Shader worker failed (%s)\n%s", job.Backend, strings.Join(workerErrors(filepath.Join(job.Dir, "worker.log")), "\n"))
	}
	data, err := os.ReadFile(details)
	if err != nil {
		return EffectInfo{}, err
	}
	var parsed struct {
		Effects json.RawMessage `json:"effects"`
	}
	if err := json.Unmarshal(data, &parsed); err != nil {
		return EffectInfo{}, fmt.Errorf("invalid shader worker report: %w", err)
	}
	return EffectInfo{Effects: parsed.Effects, Raw: data}, nil
}

// workerErrors picks the useful lines from a worker log: failures, errors and exceptions, or
// else its tail.
func workerErrors(path string) []string {
	data, err := os.ReadFile(path)
	if err != nil {
		return []string{err.Error()}
	}
	lines := strings.Split(strings.TrimRight(strings.ReplaceAll(string(data), "\r\n", "\n"), "\n"), "\n")
	var picked []string
	for _, line := range lines {
		if strings.Contains(line, "FAILED") || strings.Contains(line, "ERROR") ||
			strings.Contains(line, "Exception") || strings.Contains(line, "Caused by") {
			picked = append(picked, line)
			if len(picked) == 15 {
				break
			}
		}
	}
	if len(picked) == 0 {
		picked = lines[max(0, len(lines)-12):]
	}
	return picked
}

// EffectPicture returns the worker's frame for a single tick, or a labelled contact sheet of
// all ticks. Each frame must be w×h.
func EffectPicture(dir string, ticks []int, w, h int) (image.Image, error) {
	frames := make([]*image.NRGBA, len(ticks))
	for i, tick := range ticks {
		frame, err := ReadImage(filepath.Join(dir, strconv.Itoa(tick)+".png"))
		if err != nil {
			return nil, err
		}
		frames[i] = frame
	}
	if len(frames) == 1 {
		return frames[0], nil
	}
	return ContactSheet(frames, ticks, w, h)
}

// ParseTicks reads up to 24 increasing ticks in 0..1200, such as "0,3,8,15".
func ParseTicks(value string) ([]int, error) {
	var ticks []int
	for _, part := range strings.Split(value, ",") {
		t, err := strconv.Atoi(part)
		if err != nil {
			return nil, errTicks
		}
		ticks = append(ticks, t)
	}
	if err := checkTicks(ticks); err != nil {
		return nil, err
	}
	return ticks, nil
}

var errTicks = errors.New("Expected up to 24 increasing ticks in 0..1200")

func checkTicks(ticks []int) error {
	if len(ticks) == 0 || len(ticks) > 24 {
		return errTicks
	}
	for i, t := range ticks {
		if t < 0 || t > 1200 || i > 0 && t <= ticks[i-1] {
			return errTicks
		}
	}
	return nil
}
