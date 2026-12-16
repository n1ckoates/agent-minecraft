// Package render implements the block, world, item and model preview commands, including
// batches of named world views.
package render

import (
	"errors"
	"fmt"
	"image"
	"image/png"
	"io"
	"math"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"unicode"

	"github.com/n1ckoates/agent-minecraft/cli/internal/preview/assets"
	"github.com/n1ckoates/agent-minecraft/cli/internal/preview/item"
	"github.com/n1ckoates/agent-minecraft/cli/internal/preview/saves"
	"github.com/n1ckoates/agent-minecraft/cli/internal/preview/world"
)

// Help is the error for commands and arguments this package cannot interpret.
const Help = "See agent-minecraft preview --help for usage"

// Effect runs a post-effect chain. It reads folder/input.rgba and folder/input.depth and writes
// folder/TICK.png for every requested tick. The returned map's "effects" entry is reported.
type Effect func(folder, pack, backend, chain string, w, h int, ticks []int, start int) (map[string]any, error)

// library holds the rendering dependencies so tests can replace them.
type library struct {
	open     func(clientJar, pack string) (*assets.Assets, error)
	close    func(*assets.Assets) error
	id       func(string) (string, error)
	read     func(input, tsv string, view world.View, worker saves.Worker) ([]string, []string, []item.Entity, error)
	bake     func(*assets.Assets, []string, map[string]string) (*world.Baked, error)
	entities func(*assets.Assets, *world.Baked, []item.Entity, world.View) (*world.Baked, []world.Prop)
	check    func(world.View) error
	load     func(*world.Baked, string, world.View, []world.Prop) (*world.Scene, error)
	render   func(*world.Scene, world.View, string, string) error
	item     func(a *assets.Assets, id string, raw bool, view string, width, height int, yaw, pitch, cooldown float64, flag bool) (image.Image, error)
}

var lib = library{
	open:     assets.Open,
	close:    func(a *assets.Assets) error { return a.Close() },
	id:       assets.ID,
	read:     saves.Read,
	bake:     world.Bake,
	entities: item.BakeEntities,
	check:    world.Check,
	load:     world.Load,
	render:   world.Render,
	item:     item.Render,
}

// stderr receives progress and approximation notes.
var stderr io.Writer = os.Stderr

var flags = map[string]bool{"fullbright": true, "feet": true, "flag": true, "contact-sheet": true}

// options holds --key value pairs in the order given.
type options struct {
	order  []string
	values map[string]string
}

func (o *options) has(key string) bool { _, ok := o.values[key]; return ok }

func (o *options) remove(key string) (string, bool) {
	v, ok := o.values[key]
	if ok {
		delete(o.values, key)
		for i, k := range o.order {
			if k == key {
				o.order = append(o.order[:i], o.order[i+1:]...)
				break
			}
		}
	}
	return v, ok
}

type command struct {
	positional []string
	opts       options
	result     map[string]any
	clientJar  string
	defaults   map[string]string
	worker     saves.Worker
	effect     Effect
}

// Run renders one block, world, item or model command. args start with the command name. A world
// batch that renders some views returns its report together with an error naming the failures.
func Run(args []string, clientJar string, defaults map[string]string, worker saves.Worker, effect Effect) (map[string]any, error) {
	c := &command{
		opts:      options{values: map[string]string{}},
		result:    map[string]any{},
		clientJar: clientJar,
		defaults:  defaults,
		worker:    worker,
		effect:    effect,
	}
	if err := c.parse(args); err != nil {
		return nil, err
	}
	return c.run()
}

func (c *command) parse(args []string) error {
	for i := 0; i < len(args); i++ {
		arg := args[i]
		if !strings.HasPrefix(arg, "--") {
			c.positional = append(c.positional, arg)
			continue
		}
		key, value := arg[2:], "true"
		if !flags[key] {
			i++
			if i == len(args) || strings.HasPrefix(args[i], "--") {
				return fmt.Errorf("Missing value after %s", arg)
			}
			value = args[i]
		}
		if c.opts.has(key) {
			return fmt.Errorf("Duplicate %s", arg)
		}
		c.opts.values[key] = value
		c.opts.order = append(c.opts.order, key)
	}
	if len(c.positional) == 0 {
		return errors.New(Help)
	}
	return nil
}

func (c *command) run() (map[string]any, error) {
	name := c.positional[0]
	c.positional = c.positional[1:]
	switch name {
	case "world", "block", "item", "model":
	default:
		return nil, errors.New(Help)
	}
	c.result["command"] = name
	pack := ""
	if v, ok := c.opts.remove("pack"); ok {
		pack = absolute(v)
		if _, err := os.Stat(pack); err != nil {
			return nil, fmt.Errorf("Missing pack: %s", pack)
		}
	}
	scratch, err := os.MkdirTemp("", "agent-minecraft-preview-")
	if err != nil {
		return nil, err
	}
	defer os.RemoveAll(scratch)
	a, err := lib.open(c.clientJar, pack)
	if err != nil {
		return nil, err
	}
	defer lib.close(a)
	if name == "world" && c.opts.has("views") {
		return c.batch(a, pack, scratch)
	}
	return c.single(name, a, pack, scratch)
}

func (c *command) single(name string, a *assets.Assets, pack, scratch string) (map[string]any, error) {
	want := 2
	if name == "world" {
		want = 7
	}
	if err := c.require(want); err != nil {
		return nil, err
	}
	source := c.positional[0]
	dest := absolute(c.positional[1])
	if !strings.HasSuffix(dest, ".png") {
		return nil, errors.New("Specify a .png output file")
	}
	if name == "world" && dest == absolute(source) || dest == pack {
		return nil, errors.New("Input and output must differ")
	}
	chain, hasChain := "", false
	if name == "world" || name == "block" {
		chain, hasChain = c.opts.remove("effects")
	}
	picture := filepath.Join(scratch, "preview.png")
	var w, h int
	if name == "world" || name == "block" {
		block := name == "block"
		camera, err := c.view(block)
		if err != nil {
			return nil, err
		}
		w, h = camera.Width, camera.Height
		input := filepath.Join(scratch, "blocks.tsv")
		var states, extra []string
		var entities []item.Entity
		if block {
			if strings.IndexFunc(source, unicode.IsSpace) >= 0 {
				return nil, errors.New("Invalid block state")
			}
			state := source
			if !strings.Contains(state, ":") {
				state = "minecraft:" + state
			}
			if err := os.WriteFile(input, []byte("0\t0\t0\t"+state+"\t0\n"), 0o600); err != nil {
				return nil, err
			}
			states = []string{state}
		} else {
			states, extra, entities, err = lib.read(absolute(source), input, camera, c.worker)
			if err != nil {
				return nil, err
			}
		}
		c.result["states"] = len(states)
		if err := lib.check(camera); err != nil {
			return nil, err
		}
		baked, err := lib.bake(a, union(states, extra), c.defaults)
		if err != nil {
			return nil, err
		}
		var props []world.Prop
		if len(entities) > 0 {
			baked, props = lib.entities(a, baked, entities, camera)
		}
		c.result["props"] = len(props)
		scene, err := lib.load(baked, input, camera, props)
		if err != nil {
			return nil, err
		}
		base := ""
		if hasChain {
			base = filepath.Join(scratch, "input")
		}
		if err := lib.render(scene, camera, picture, base); err != nil {
			return nil, err
		}
	} else {
		view, err := c.choice("view", "turntable", "firstperson", "thirdperson", "head", "gui")
		if err != nil {
			return nil, err
		}
		fallback := "512x512"
		switch view {
		case "firstperson":
			fallback = "960x540"
		case "thirdperson":
			fallback = "480x640"
		}
		size, err := c.size(fallback)
		if err != nil {
			return nil, err
		}
		id, err := lib.id(source)
		if err != nil {
			return nil, err
		}
		yaw, err := c.number("yaw", math.NaN(), -3600, 3600)
		if err != nil {
			return nil, err
		}
		pitch, err := c.number("pitch", math.NaN(), -90, 90)
		if err != nil {
			return nil, err
		}
		cooldown, err := c.number("cooldown", 0, 0, 1)
		if err != nil {
			return nil, err
		}
		_, flag := c.opts.remove("flag")
		img, err := lib.item(a, id, name == "model", view, size[0], size[1], yaw, pitch, cooldown, flag)
		if err != nil {
			return nil, err
		}
		b := img.Bounds()
		w, h = b.Dx(), b.Dy()
		if err := writePNG(picture, img); err != nil {
			return nil, err
		}
	}
	if hasChain {
		ids, err := c.ids(chain)
		if err != nil {
			return nil, err
		}
		start, err := c.integer("start", 100, 0, 10000000)
		if err != nil {
			return nil, err
		}
		raw, present := c.opts.remove("ticks")
		ticks, err := parseTicks(raw, present)
		if err != nil {
			return nil, err
		}
		backend, err := c.backend()
		if err != nil {
			return nil, err
		}
		if err := c.noExtra(); err != nil {
			return nil, err
		}
		if c.effect == nil {
			return nil, errors.New("Post effects are unavailable")
		}
		info, err := c.effect(scratch, pack, backend, ids, w, h, ticks, start)
		if err != nil {
			return nil, err
		}
		c.result["backend"] = backend
		c.result["effects"] = info["effects"]
		c.result["ticks"] = ticks
		if len(ticks) == 1 {
			picture = filepath.Join(scratch, strconv.Itoa(ticks[0])+".png")
		} else if err := tickSheet(scratch, ticks, w, h, picture); err != nil {
			return nil, err
		}
	}
	if err := c.noExtra(); err != nil {
		return nil, err
	}
	img, err := readImage(picture)
	if err != nil {
		return nil, err
	}
	c.result["width"] = img.Bounds().Dx()
	c.result["height"] = img.Bounds().Dy()
	if err := os.MkdirAll(filepath.Dir(dest), 0o755); err != nil {
		return nil, err
	}
	if err := move(picture, dest); err != nil {
		return nil, err
	}
	c.result["path"] = dest
	return c.result, nil
}

// ids qualifies every ID in a comma-separated effect chain.
func (c *command) ids(chain string) (string, error) {
	parts := strings.Split(chain, ",")
	for i, p := range parts {
		id, err := lib.id(p)
		if err != nil {
			return "", err
		}
		parts[i] = id
	}
	return strings.Join(parts, ","), nil
}

// chainOf normalizes a chain, returning "" when value is blank.
func chainOf(value string) (string, error) {
	if strings.TrimSpace(value) == "" {
		return "", nil
	}
	return (&command{}).ids(value)
}

// parseTicks reads up to 24 increasing ticks in 0..1200, defaulting to tick 10 when absent.
func parseTicks(value string, present bool) ([]int, error) {
	if !present {
		return []int{10}, nil
	}
	var times []int
	for _, s := range strings.Split(value, ",") {
		t, err := parseInt(s)
		if err != nil {
			return nil, err
		}
		if t < 0 || t > 1200 || len(times) > 0 && t <= times[len(times)-1] || len(times) >= 24 {
			return nil, errors.New("Expected up to 24 increasing ticks in 0..1200")
		}
		times = append(times, t)
	}
	return times, nil
}

// view builds the camera for a block or single world command.
func (c *command) view(block bool) (world.View, error) {
	var x, y, z, yaw, pitch float64
	if block {
		var err error
		if yaw, err = c.number("yaw", 150, -3600, 3600); err != nil {
			return world.View{}, err
		}
		if pitch, err = c.number("pitch", 25, -90, 90); err != nil {
			return world.View{}, err
		}
		reach := 3.3 * math.Cos(radians(pitch))
		x = 0.5 + reach*math.Sin(radians(yaw))
		z = 0.5 - reach*math.Cos(radians(yaw))
		y = 0.5 + 3.3*math.Sin(radians(pitch))
	} else {
		var v [5]float64
		for i := range v {
			n, err := c.coordinate(i + 2)
			if err != nil {
				return world.View{}, err
			}
			v[i] = n
			if i == 1 {
				if _, ok := c.opts.remove("feet"); ok {
					v[i] += 1.62
				}
			}
		}
		x, y, z, yaw, pitch = v[0], v[1], v[2], v[3], v[4]
		if math.Abs(pitch) > 90 {
			return world.View{}, errors.New("Pitch must be between -90 and 90")
		}
	}
	s, err := c.settings(block, c.isRegion())
	if err != nil {
		return world.View{}, err
	}
	s.X, s.Y, s.Z, s.Yaw, s.Pitch = x, y, z, yaw, pitch
	return s, nil
}

// radians matches Java's Math.toRadians.
func radians(deg float64) float64 { return deg * (math.Pi / 180) }

// settings reads size, lighting, sampling and distance options, with the eye at the origin.
func (c *command) settings(block, save bool) (world.View, error) {
	var v world.View
	size := "800x500"
	fov, distance, night := 70.0, 160.0, "night"
	if block {
		size, fov, night = "512x512", 33, "day"
	}
	if save {
		distance = 48
	}
	wh, err := c.size(size)
	if err != nil {
		return v, err
	}
	v.Width, v.Height = wh[0], wh[1]
	if v.FOV, err = c.number("fov", fov, 1, 170); err != nil {
		return v, err
	}
	if v.Samples, err = c.integer("samples", 3, 1, 8); err != nil {
		return v, err
	}
	other := "day"
	if block {
		other = "night"
	}
	t, err := c.choice("time", night, other)
	if err != nil {
		return v, err
	}
	v.Night = t == "night"
	if v.Brightness, err = c.number("brightness", 0.5, 0, 1); err != nil {
		return v, err
	}
	_, v.Fullbright = c.opts.remove("fullbright")
	if v.Distance, err = c.number("distance", distance, 1, 512); err != nil {
		return v, err
	}
	return v, nil
}

func (c *command) isRegion() bool {
	if len(c.positional) != 7 {
		return false
	}
	return isSave(absolute(c.positional[0]))
}

// isSave reports whether input names a region file or a world directory.
func isSave(input string) bool {
	if strings.HasSuffix(input, ".mca") {
		return true
	}
	info, err := os.Stat(input)
	return err == nil && info.IsDir()
}

func (c *command) coordinate(i int) (float64, error) {
	value, err := parseDouble(c.positional[i])
	if err != nil {
		return 0, err
	}
	if math.IsNaN(value) || math.IsInf(value, 0) || math.Abs(value) > 30000000 {
		return 0, errors.New("Invalid coordinate or angle")
	}
	return value, nil
}

// require checks the positional count, excluding the command name.
func (c *command) require(count int) error {
	if len(c.positional) != count {
		return errors.New(Help)
	}
	return nil
}

func (c *command) noExtra() error {
	if len(c.opts.order) > 0 {
		return fmt.Errorf("Unexpected option --%s", c.opts.order[0])
	}
	return nil
}

func (c *command) size(fallback string) ([2]int, error) {
	value, ok := c.opts.remove("size")
	if !ok {
		value = fallback
	}
	parts := strings.Split(value, "x")
	if len(parts) != 2 {
		return [2]int{}, errors.New("Expected --size WIDTHxHEIGHT")
	}
	w, err := parseInt(parts[0])
	if err != nil {
		return [2]int{}, err
	}
	h, err := parseInt(parts[1])
	if err != nil {
		return [2]int{}, err
	}
	if err := checkSize(w, h); err != nil {
		return [2]int{}, err
	}
	return [2]int{w, h}, nil
}

func (c *command) backend() (string, error) { return c.choice("backend", "vulkan", "opengl") }

func (c *command) choice(key, fallback string, values ...string) (string, error) {
	value, ok := c.opts.remove(key)
	if !ok || value == fallback {
		return fallback, nil
	}
	for _, v := range values {
		if v == value {
			return value, nil
		}
	}
	return "", fmt.Errorf("Invalid --%s: %s", key, value)
}

func (c *command) integer(key string, fallback, low, high int) (int, error) {
	raw, ok := c.opts.remove(key)
	if !ok {
		return fallback, nil
	}
	value, err := parseInt(raw)
	if err != nil {
		return 0, err
	}
	if value < low || value > high {
		return 0, fmt.Errorf("--%s outside %d..%d", key, low, high)
	}
	return value, nil
}

func (c *command) number(key string, fallback, low, high float64) (float64, error) {
	raw, ok := c.opts.remove(key)
	if !ok {
		return fallback, nil
	}
	value, err := parseDouble(raw)
	if err != nil {
		return 0, err
	}
	if math.IsNaN(value) || math.IsInf(value, 0) || value < low || value > high {
		return 0, fmt.Errorf("--%s outside %s..%s", key, javaDouble(low), javaDouble(high))
	}
	return value, nil
}

func absolute(p string) string {
	if a, err := filepath.Abs(p); err == nil {
		return a
	}
	return filepath.Clean(p)
}

func union(lists ...[]string) []string {
	seen := map[string]bool{}
	var all []string
	for _, list := range lists {
		for _, s := range list {
			if !seen[s] {
				seen[s] = true
				all = append(all, s)
			}
		}
	}
	return all
}

// parseInt accepts what Java's Integer.parseInt accepts.
func parseInt(s string) (int, error) {
	v, err := strconv.ParseInt(s, 10, 32)
	if err != nil {
		return 0, fmt.Errorf("For input string: %q", s)
	}
	return int(v), nil
}

// parseDouble accepts the decimal and hexadecimal forms of Java's Double.parseDouble.
func parseDouble(raw string) (float64, error) {
	s := strings.TrimFunc(raw, func(r rune) bool { return r <= ' ' })
	switch strings.TrimLeft(s, "+-") {
	case "Infinity":
		if strings.HasPrefix(s, "-") {
			return math.Inf(-1), nil
		}
		return math.Inf(1), nil
	case "NaN":
		return math.NaN(), nil
	}
	if n := len(s); n > 1 && strings.ContainsRune("dDfF", rune(s[n-1])) {
		s = s[:n-1]
	}
	lower := strings.ToLower(s)
	if strings.Contains(lower, "_") || strings.Contains(lower, "in") || strings.Contains(lower, "na") {
		return 0, fmt.Errorf("For input string: %q", raw)
	}
	v, err := strconv.ParseFloat(s, 64)
	if err != nil && !errors.Is(err, strconv.ErrRange) {
		return 0, fmt.Errorf("For input string: %q", raw)
	}
	return v, nil
}

// javaDouble formats v like Java's Double.toString.
func javaDouble(v float64) string {
	switch {
	case math.IsNaN(v):
		return "NaN"
	case math.IsInf(v, 1):
		return "Infinity"
	case math.IsInf(v, -1):
		return "-Infinity"
	case v == 0:
		if math.Signbit(v) {
			return "-0.0"
		}
		return "0.0"
	}
	if a := math.Abs(v); a >= 1e-3 && a < 1e7 {
		s := strconv.FormatFloat(v, 'f', -1, 64)
		if !strings.Contains(s, ".") {
			s += ".0"
		}
		return s
	}
	s := strconv.FormatFloat(v, 'e', -1, 64)
	mantissa, exp, _ := strings.Cut(s, "e")
	if !strings.Contains(mantissa, ".") {
		mantissa += ".0"
	}
	e, _ := strconv.Atoi(exp)
	return mantissa + "E" + strconv.Itoa(e)
}

func writePNG(path string, img image.Image) error {
	f, err := os.Create(path)
	if err != nil {
		return err
	}
	if err := png.Encode(f, img); err != nil {
		f.Close()
		return err
	}
	return f.Close()
}
