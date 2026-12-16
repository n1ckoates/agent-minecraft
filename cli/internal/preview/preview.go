// Package preview runs offline previews. Textures and flat post effects are prepared in Go,
// pack checks and effects run in the EffectLab GPU worker, and the remaining commands use the
// Java renderer.
package preview

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"image"
	"io"
	"math"
	"os"
	"os/exec"
	"os/signal"
	"path/filepath"
	"slices"
	"strconv"
	"strings"
	"syscall"

	"github.com/n1ckoates/agent-minecraft/cli/internal/preview/assets"
)

// Resolver supplies the verified vanilla client JAR. When Java is needed it also installs the
// ordered classpath, starting with preview.jar.
type Resolver func(needsJava bool) (clientJar, classpath string, err error)

const (
	helpError = "See agent-minecraft preview --help for usage"
	mainClass = "com.nickoates.agentminecraft.preview.Main"
)

// run executes `agent-minecraft preview ARGS`, printing a JSON result to stdout. Callers handle
// help and --version. Java renderer commands replace the current process and do not return on
// success.
func run(args []string, resolve Resolver) error {
	return env{
		resolve:  resolve,
		stdout:   os.Stdout,
		lookJava: func() (string, error) { return exec.LookPath("java") },
		exec:     syscall.Exec,
		context: func() (context.Context, context.CancelFunc) {
			return signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
		},
	}.run(args)
}

type env struct {
	resolve  Resolver
	stdout   io.Writer
	lookJava func() (string, error)
	exec     func(argv0 string, argv, envv []string) error
	context  func() (context.Context, context.CancelFunc)
}

// result keeps the established field order.
type result struct {
	Command string          `json:"command"`
	Check   json.RawMessage `json:"check,omitempty"`
	Backend string          `json:"backend,omitempty"`
	Effects json.RawMessage `json:"effects,omitempty"`
	Ticks   []int           `json:"ticks,omitempty"`
	Width   int             `json:"width,omitempty"`
	Height  int             `json:"height,omitempty"`
	Path    string          `json:"path,omitempty"`
}

func (e env) run(args []string) error {
	if len(args) > 0 && (args[0] == "inspect" || args[0] == "slice") {
		return e.java(args)
	}
	o, err := parse(args)
	if err != nil {
		return err
	}
	if len(o.positional) == 0 {
		return errors.New(helpError)
	}
	command := o.positional[0]
	o.positional = o.positional[1:]
	switch command {
	case "world", "block", "item", "model":
		return e.java(args)
	case "texture", "effect", "check":
	default:
		return errors.New(helpError)
	}
	pack := ""
	if value, ok := o.take("pack"); ok {
		pack = absolute(value)
		if _, err := os.Stat(pack); err != nil {
			return fmt.Errorf("Missing pack: %s", pack)
		}
	}
	c := &call{env: e, options: o, pack: pack, out: result{Command: command}}
	switch command {
	case "texture":
		err = c.texture()
	case "effect":
		err = c.effect()
	default:
		err = c.check()
	}
	if err != nil {
		return err
	}
	return json.NewEncoder(e.stdout).Encode(c.out)
}

// java hands the command to the Java renderer, keeping signals, exit status and the working directory.
func (e env) java(args []string) error {
	java, err := e.lookJava()
	if err != nil {
		return fmt.Errorf("preview needs Java on PATH: %w", err)
	}
	_, classpath, err := e.resolve(true)
	if err != nil {
		return err
	}
	argv := append([]string{java, "-Djava.awt.headless=true", "-Dlog4j2.configurationFile=classpath:agent-minecraft-preview-logging.xml",
		"-cp", classpath, mainClass}, args...)
	return e.exec(java, argv, os.Environ())
}

type call struct {
	env
	*options
	pack string
	out  result
}

func (c *call) require(n int) error {
	if len(c.positional) != n {
		return errors.New(helpError)
	}
	return nil
}

// output validates OUT.png and that it overwrites none of the inputs.
func (c *call) output(value string, inputs ...string) (string, error) {
	dest := absolute(value)
	if !strings.HasSuffix(dest, ".png") {
		return "", errors.New("Specify a .png output file")
	}
	if dest == c.pack || slices.Contains(inputs, dest) {
		return "", errors.New("Input and output must differ")
	}
	return dest, nil
}

func (c *call) texture() error {
	if err := c.require(2); err != nil {
		return err
	}
	source := c.positional[0]
	dest, err := c.output(c.positional[1], absolute(source))
	if err != nil {
		return err
	}
	scale, err := c.integer("scale", 1, 1, 128)
	if err != nil {
		return err
	}
	frame, err := c.integer("frame", -1, 0, 8192)
	if err != nil {
		return err
	}
	if err := c.noExtra(); err != nil {
		return err
	}
	original, err := c.textureImage(source)
	if err != nil {
		return err
	}
	img, err := Texture(original, scale, frame)
	if err != nil {
		return err
	}
	if err := WritePNG(dest, img); err != nil {
		return err
	}
	c.out.Width, c.out.Height, c.out.Path = img.Rect.Dx(), img.Rect.Dy(), dest
	return nil
}

// textureImage reads a local PNG without Java or Minecraft files, or a resource from the pack
// layered over the client JAR.
func (c *call) textureImage(source string) (*image.NRGBA, error) {
	if strings.HasSuffix(source, ".png") {
		return ReadImage(source)
	}
	if _, err := assets.ID(source); err != nil {
		return nil, err
	}
	client, _, err := c.resolve(false)
	if err != nil {
		return nil, err
	}
	a, err := assets.Open(client, c.pack)
	if err != nil {
		return nil, err
	}
	defer a.Close()
	data, err := a.Read("textures", source, ".png")
	if err != nil {
		return nil, err
	}
	if data == nil {
		return nil, fmt.Errorf("Missing texture: %s", source)
	}
	img, err := decode(bytes.NewReader(data))
	if errors.Is(err, errSize) {
		return nil, err
	} else if err != nil {
		return nil, fmt.Errorf("Invalid texture: %s", source)
	}
	return img, nil
}

func (c *call) effect() error {
	if err := c.require(3); err != nil {
		return err
	}
	chain, input := c.positional[0], absolute(c.positional[1])
	inputs := []string{input}
	change, switching := c.take("switch")
	if switching {
		change = absolute(change)
		inputs = append(inputs, change)
	}
	dest, err := c.output(c.positional[2], inputs...)
	if err != nil {
		return err
	}
	meters, err := c.number("depth", 4, 0.05, 100000)
	if err != nil {
		return err
	}
	var ids []string
	for _, part := range strings.Split(chain, ",") {
		id, err := assets.ID(part)
		if err != nil {
			return err
		}
		ids = append(ids, id)
	}
	swap := -1
	if switching {
		if _, ok := c.values["at"]; !ok {
			return errors.New("--switch requires --at TICK")
		}
		if swap, err = c.integer("at", 0, 0, 1200); err != nil {
			return err
		}
	}
	start, err := c.integer("start", 100, 0, 10000000)
	if err != nil {
		return err
	}
	ticks := []int{10}
	if value, ok := c.take("ticks"); ok {
		if ticks, err = ParseTicks(value); err != nil {
			return err
		}
	}
	if swap > ticks[len(ticks)-1] {
		return errors.New("--at must be within the requested timeline")
	}
	backend, err := c.choice("backend", Backends...)
	if err != nil {
		return err
	}
	if err := c.noExtra(); err != nil {
		return err
	}
	img, err := ReadImage(input)
	if err != nil {
		return err
	}
	var changed *image.NRGBA
	if switching {
		if changed, err = ReadImage(change); err != nil {
			return err
		}
		if changed.Rect.Size() != img.Rect.Size() {
			return errors.New("Both frames must have the same dimensions")
		}
	}
	w, h := img.Rect.Dx(), img.Rect.Dy()
	return c.worker(backend, func(job *EffectJob) error {
		job.Chain, job.Width, job.Height, job.Ticks, job.Start, job.Swap = strings.Join(ids, ","), w, h, ticks, start, swap
		if err := WriteFlatScene(job.Dir, "input", img, meters); err != nil {
			return err
		}
		if changed != nil {
			return WriteFlatScene(job.Dir, "changed", changed, meters)
		}
		return nil
	}, func(job EffectJob, info EffectInfo) error {
		picture, err := EffectPicture(job.Dir, ticks, w, h)
		if err != nil {
			return err
		}
		if err := WritePNG(dest, picture); err != nil {
			return err
		}
		size := picture.Bounds().Size()
		c.out.Backend, c.out.Effects, c.out.Ticks = backend, info.Effects, ticks
		c.out.Width, c.out.Height, c.out.Path = size.X, size.Y, dest
		return nil
	})
}

func (c *call) check() error {
	if err := c.require(0); err != nil {
		return err
	}
	if c.pack == "" {
		return errors.New("check needs --pack DIR_OR_ZIP")
	}
	backend, err := c.choice("backend", Backends...)
	if err != nil {
		return err
	}
	if err := c.noExtra(); err != nil {
		return err
	}
	return c.worker(backend, func(job *EffectJob) error {
		job.Chain, job.Swap = CheckChain, -1
		return nil
	}, func(_ EffectJob, info EffectInfo) error {
		c.out.Check = info.Raw
		return nil
	})
}

// worker runs EffectLab in a private scratch directory that is removed afterwards.
func (c *call) worker(backend string, prepare func(*EffectJob) error, finish func(EffectJob, EffectInfo) error) error {
	java, err := c.lookJava()
	if err != nil {
		return fmt.Errorf("preview needs Java on PATH: %w", err)
	}
	client, classpath, err := c.resolve(true)
	if err != nil {
		return err
	}
	dir, err := os.MkdirTemp("", "agent-minecraft-preview-")
	if err != nil {
		return err
	}
	defer os.RemoveAll(dir)
	job := EffectJob{Java: java, Classpath: classpath, ClientJar: client, Pack: c.pack, Backend: backend, Dir: dir}
	if err := prepare(&job); err != nil {
		return err
	}
	ctx, stop := c.context()
	defer stop()
	info, err := RunEffects(ctx, job)
	if job.Chain == CheckChain && ctx.Err() == nil {
		info.Raw, err = checkReferences(job, info.Raw, err)
	}
	if err != nil {
		return err
	}
	return finish(job, info)
}

func absolute(path string) string {
	abs, err := filepath.Abs(path)
	if err != nil {
		return filepath.Clean(path)
	}
	return abs
}

// flags are options without a value.
var flags = map[string]bool{"fullbright": true, "feet": true, "flag": true, "contact-sheet": true}

// options mirrors the Java renderer's parser: options may appear anywhere, each at most once.
type options struct {
	positional []string
	values     map[string]string
	order      []string
}

func parse(args []string) (*options, error) {
	o := &options{values: map[string]string{}}
	for i := 0; i < len(args); i++ {
		arg := args[i]
		if !strings.HasPrefix(arg, "--") {
			o.positional = append(o.positional, arg)
			continue
		}
		key, value := arg[2:], "true"
		if !flags[key] {
			i++
			if i == len(args) || strings.HasPrefix(args[i], "--") {
				return nil, fmt.Errorf("Missing value after %s", arg)
			}
			value = args[i]
		}
		if _, dup := o.values[key]; dup {
			return nil, fmt.Errorf("Duplicate %s", arg)
		}
		o.values[key] = value
		o.order = append(o.order, key)
	}
	return o, nil
}

func (o *options) take(key string) (string, bool) {
	value, ok := o.values[key]
	delete(o.values, key)
	return value, ok
}

func (o *options) noExtra() error {
	for _, key := range o.order {
		if _, ok := o.values[key]; ok {
			return fmt.Errorf("Unexpected option --%s", key)
		}
	}
	return nil
}

func (o *options) integer(key string, fallback, low, high int) (int, error) {
	raw, ok := o.take(key)
	if !ok {
		return fallback, nil
	}
	value, err := strconv.Atoi(raw)
	if err != nil {
		return 0, fmt.Errorf("Invalid --%s: %s", key, raw)
	}
	if value < low || value > high {
		return 0, fmt.Errorf("--%s outside %d..%d", key, low, high)
	}
	return value, nil
}

func (o *options) number(key string, fallback, low, high float64) (float64, error) {
	raw, ok := o.take(key)
	if !ok {
		return fallback, nil
	}
	value, err := strconv.ParseFloat(strings.TrimSpace(raw), 64)
	if err != nil || math.IsNaN(value) || math.IsInf(value, 0) {
		return 0, fmt.Errorf("Invalid --%s: %s", key, raw)
	}
	if value < low || value > high {
		return 0, fmt.Errorf("--%s outside %s..%s", key, decimal(low), decimal(high))
	}
	return value, nil
}

func decimal(v float64) string {
	if v == math.Trunc(v) {
		return strconv.FormatFloat(v, 'f', 1, 64)
	}
	return strconv.FormatFloat(v, 'f', -1, 64)
}

// choice accepts one of values, defaulting to the first.
func (o *options) choice(key string, values ...string) (string, error) {
	value, ok := o.take(key)
	if !ok {
		return values[0], nil
	}
	if !slices.Contains(values, value) {
		return "", fmt.Errorf("Invalid --%s: %s", key, value)
	}
	return value, nil
}
