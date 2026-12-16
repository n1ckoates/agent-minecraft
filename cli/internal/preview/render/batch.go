package render

import (
	"errors"
	"fmt"
	"math"
	"os"
	"path/filepath"
	"regexp"
	"sort"
	"strconv"
	"strings"

	"github.com/n1ckoates/agent-minecraft/cli/internal/preview/assets"
	"github.com/n1ckoates/agent-minecraft/cli/internal/preview/item"
	"github.com/n1ckoates/agent-minecraft/cli/internal/preview/pictures"
	"github.com/n1ckoates/agent-minecraft/cli/internal/preview/saves"
	"github.com/n1ckoates/agent-minecraft/cli/internal/preview/world"
)

const (
	// MaxViews limits the records in one views file.
	MaxViews = 256
	// Sheet is the reserved name of the contact sheet.
	Sheet = "contact-sheet"
	// share lets a read cover a box this many times wider than its widest member before views
	// read separately.
	share = 1.5
)

var viewName = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$`)

var viewKeys = map[string]bool{
	"name": true, "position": true, "yaw": true, "pitch": true, "feet": true, "size": true,
	"fov": true, "samples": true, "time": true, "brightness": true, "fullbright": true,
	"distance": true, "effects": true, "ticks": true,
}

// shot is a named camera with its settings. effects is a normalized chain, or "" for none.
type shot struct {
	name    string
	view    world.View
	effects string
	ticks   []int
}

// batchDefaults holds the command-line settings each record starts from. The eye fields of view
// are unused.
type batchDefaults struct {
	view    world.View
	feet    bool
	effects string
	ticks   []int
}

// batch renders every view in a --views file.
func (c *command) batch(a *assets.Assets, pack, scratch string) (map[string]any, error) {
	if err := c.require(1); err != nil {
		return nil, err
	}
	source := absolute(c.positional[0])
	if _, err := os.Stat(source); err != nil {
		return nil, fmt.Errorf("Missing input: %s", source)
	}
	viewsValue, _ := c.opts.remove("views")
	viewsFile := absolute(viewsValue)
	out, ok := c.opts.remove("out")
	if !ok {
		return nil, errors.New("world --views needs --out DIR")
	}
	_, sheet := c.opts.remove("contact-sheet")
	_, feet := c.opts.remove("feet")
	settings, err := c.settings(false, isSave(source))
	if err != nil {
		return nil, err
	}
	rawChain, _ := c.opts.remove("effects")
	chain, err := chainOf(rawChain)
	if err != nil {
		return nil, err
	}
	timing := c.opts.has("ticks") || c.opts.has("start") || c.opts.has("backend")
	rawTicks, present := c.opts.remove("ticks")
	ticks, err := parseTicks(rawTicks, present)
	if err != nil {
		return nil, err
	}
	start, err := c.integer("start", 100, 0, 10000000)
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
	data, err := os.ReadFile(viewsFile)
	if err != nil {
		return nil, err
	}
	shots, err := parseViews(data, batchDefaults{settings, feet, chain, ticks})
	if err != nil {
		return nil, err
	}
	effects := false
	for _, s := range shots {
		effects = effects || s.effects != ""
	}
	if timing && !effects {
		return nil, errors.New("--ticks, --start and --backend need effects")
	}
	var effect func(folder, chain string, w, h int, ticks []int) (map[string]any, error)
	if c.effect != nil {
		effect = func(folder, chain string, w, h int, ticks []int) (map[string]any, error) {
			return c.effect(folder, pack, backend, chain, w, h, ticks, start)
		}
	}
	report, err := renderViews(source, shots, absolute(out), sheet, pack, scratch, a, c.defaults, c.worker, effect)
	if report == nil {
		return nil, err
	}
	if effects {
		c.result["backend"] = backend
	}
	for k, v := range report {
		c.result[k] = v
	}
	return c.result, err
}

// Parsing

func parseViews(data []byte, d batchDefaults) ([]shot, error) {
	root, err := parseJSON(data)
	if err != nil {
		return nil, fmt.Errorf("Views file is not valid JSON: %v", err)
	}
	if root.kind != jsonArray || len(root.items) == 0 {
		return nil, errors.New("Views file must hold a non-empty JSON array of camera records")
	}
	if len(root.items) > MaxViews {
		return nil, fmt.Errorf("Views file holds more than %d views", MaxViews)
	}
	var shots []shot
	names := map[string]bool{}
	for i, o := range root.items {
		where := fmt.Sprintf("views[%d]", i)
		if o.kind != jsonObject {
			return nil, fmt.Errorf("%s: expected an object", where)
		}
		for _, key := range o.keys {
			if !viewKeys[key] {
				return nil, fmt.Errorf("%s: unknown key %q", where, key)
			}
		}
		name, ok, err := text(o, "name", where)
		if err != nil {
			return nil, err
		}
		if !ok {
			return nil, fmt.Errorf("%s: missing name", where)
		}
		if !viewName.MatchString(name) {
			return nil, fmt.Errorf("%s: name must be 1-64 letters, digits, '.', '_' or '-', starting with a letter or digit", where)
		}
		// Case-insensitive file systems would let two views overwrite one file.
		lower := strings.ToLower(name)
		if lower == Sheet || names[lower] {
			return nil, fmt.Errorf("%s: duplicate or reserved name %s", where, name)
		}
		names[lower] = true
		s, err := parseShot(o, name, where+" ("+name+")", d)
		if err != nil {
			return nil, err
		}
		shots = append(shots, s)
	}
	return shots, nil
}

func parseShot(o jsonValue, name, where string, d batchDefaults) (shot, error) {
	base := d.view
	position, ok := o.vals["position"]
	if !ok || position.kind != jsonArray || len(position.items) != 3 {
		return shot{}, fmt.Errorf("%s: position must be [x, y, z]", where)
	}
	var eye [3]float64
	for k := range eye {
		v, err := coordinate(position.items[k], where+": position")
		if err != nil {
			return shot{}, err
		}
		eye[k] = v
	}
	if !o.has("yaw") || !o.has("pitch") {
		return shot{}, fmt.Errorf("%s: yaw and pitch are required", where)
	}
	yaw, err := coordinate(o.vals["yaw"], where+": yaw")
	if err != nil {
		return shot{}, err
	}
	pitch, err := number(o, "pitch", where, 0, -90, 90)
	if err != nil {
		return shot{}, err
	}
	feet, err := boolean(o, "feet", where, d.feet)
	if err != nil {
		return shot{}, err
	}
	size := [2]int{base.Width, base.Height}
	if e, ok := o.vals["size"]; ok {
		if size, err = parseSize(e, where); err != nil {
			return shot{}, err
		}
	}
	time, hasTime, err := text(o, "time", where)
	if err != nil {
		return shot{}, err
	}
	if hasTime && time != "day" && time != "night" {
		return shot{}, fmt.Errorf("%s: time must be day or night", where)
	}
	v := world.View{X: eye[0], Y: eye[1], Z: eye[2], Yaw: yaw, Pitch: pitch, Width: size[0], Height: size[1]}
	if feet {
		v.Y += 1.62
	}
	if v.FOV, err = number(o, "fov", where, base.FOV, 1, 170); err != nil {
		return shot{}, err
	}
	samples, err := integer(o, "samples", where, float64(base.Samples), 1, 8)
	if err != nil {
		return shot{}, err
	}
	v.Samples = int(samples)
	v.Night = base.Night
	if hasTime {
		v.Night = time == "night"
	}
	if v.Brightness, err = number(o, "brightness", where, base.Brightness, 0, 1); err != nil {
		return shot{}, err
	}
	if v.Fullbright, err = boolean(o, "fullbright", where, base.Fullbright); err != nil {
		return shot{}, err
	}
	if v.Distance, err = number(o, "distance", where, base.Distance, 1, 512); err != nil {
		return shot{}, err
	}
	effects := d.effects
	if e, ok := o.vals["effects"]; ok {
		if effects, err = parseEffects(e, where); err != nil {
			return shot{}, err
		}
	}
	ticks := d.ticks
	if e, ok := o.vals["ticks"]; ok {
		if effects == "" {
			return shot{}, fmt.Errorf("%s: ticks need effects", where)
		}
		if ticks, err = parseShotTicks(e, where); err != nil {
			return shot{}, err
		}
	}
	return shot{name, v, effects, ticks}, nil
}

func coordinate(e jsonValue, where string) (float64, error) {
	if e.kind != jsonNumber {
		return 0, fmt.Errorf("%s must be a number", where)
	}
	value, err := parseDouble(e.text)
	if err != nil {
		return 0, err
	}
	if math.IsNaN(value) || math.IsInf(value, 0) || math.Abs(value) > 30000000 {
		return 0, fmt.Errorf("%s is out of range", where)
	}
	return value, nil
}

func number(o jsonValue, key, where string, fallback, low, high float64) (float64, error) {
	e, ok := o.vals[key]
	if !ok {
		return fallback, nil
	}
	value, err := coordinate(e, where+": "+key)
	if err != nil {
		return 0, err
	}
	if value < low || value > high {
		return 0, fmt.Errorf("%s: %s outside %s..%s", where, key, javaDouble(low), javaDouble(high))
	}
	return value, nil
}

func integer(o jsonValue, key, where string, fallback, low, high float64) (int64, error) {
	value, err := number(o, key, where, fallback, low, high)
	if err != nil {
		return 0, err
	}
	if value != math.RoundToEven(value) {
		return 0, fmt.Errorf("%s: %s must be a whole number", where, key)
	}
	return int64(value), nil
}

func boolean(o jsonValue, key, where string, fallback bool) (bool, error) {
	e, ok := o.vals[key]
	if !ok {
		return fallback, nil
	}
	if e.kind != jsonBool {
		return false, fmt.Errorf("%s: %s must be true or false", where, key)
	}
	return e.text == "true", nil
}

func text(o jsonValue, key, where string) (string, bool, error) {
	e, ok := o.vals[key]
	if !ok {
		return "", false, nil
	}
	if e.kind != jsonString {
		return "", false, fmt.Errorf("%s: %s must be a string", where, key)
	}
	return e.text, true, nil
}

func parseSize(e jsonValue, where string) ([2]int, error) {
	bad := fmt.Errorf("%s: size must be \"WIDTHxHEIGHT\" or [width, height]", where)
	var w, h int
	var ok1, ok2 bool
	switch {
	case e.kind == jsonArray && len(e.items) == 2:
		w, ok1 = whole(e.items[0])
		h, ok2 = whole(e.items[1])
	case e.kind == jsonString:
		parts := strings.Split(e.text, "x")
		if len(parts) == 2 {
			a, err1 := strconv.ParseInt(parts[0], 10, 32)
			b, err2 := strconv.ParseInt(parts[1], 10, 32)
			w, h, ok1, ok2 = int(a), int(b), err1 == nil, err2 == nil
		}
	}
	if !ok1 || !ok2 {
		return [2]int{}, bad
	}
	if err := pictures.CheckSize(w, h); err != nil {
		return [2]int{}, fmt.Errorf("%s: %v", where, err)
	}
	return [2]int{w, h}, nil
}

func whole(e jsonValue) (int, bool) {
	if e.kind != jsonNumber {
		return 0, false
	}
	value, err := parseDouble(e.text)
	if err != nil || value != math.RoundToEven(value) || math.Abs(value) > math.MaxInt32 {
		return 0, false
	}
	return int(value), true
}

func parseEffects(e jsonValue, where string) (string, error) {
	switch e.kind {
	case jsonNull:
		return "", nil
	case jsonString:
		return chainOf(e.text)
	case jsonArray:
		var ids []string
		for _, id := range e.items {
			if id.kind != jsonString || strings.TrimSpace(id.text) == "" {
				return "", fmt.Errorf("%s: effects must be IDs", where)
			}
			ids = append(ids, id.text)
		}
		if len(ids) == 0 {
			return "", nil
		}
		return chainOf(strings.Join(ids, ","))
	}
	return "", fmt.Errorf("%s: effects must be a string, an array of IDs or null", where)
}

func parseShotTicks(e jsonValue, where string) ([]int, error) {
	value := "?"
	switch {
	case e.primitive():
		value = e.text
	case e.kind == jsonArray:
		parts := make([]string, len(e.items))
		for i, t := range e.items {
			parts[i] = "?"
			if t.primitive() {
				parts[i] = t.text
			}
		}
		value = strings.Join(parts, ",")
	}
	ticks, err := parseTicks(value, true)
	if err != nil {
		return nil, fmt.Errorf("%s: ticks: expected up to 24 increasing ticks in 0..1200", where)
	}
	return ticks, nil
}

// Grouping

type box [7]float64 // low xyz, high xyz, widest member

// reach is how far a read keeps blocks from the eye on every axis.
func reach(v world.View) float64 { return v.Distance + 1 }

func ownBox(v world.View) box {
	r := reach(v)
	return box{v.X - r, v.Y - r, v.Z - r, v.X + r, v.Y + r, v.Z + r, 2 * r}
}

func merge(a, b box) box {
	return box{
		math.Min(a[0], b[0]), math.Min(a[1], b[1]), math.Min(a[2], b[2]),
		math.Max(a[3], b[3]), math.Max(a[4], b[4]), math.Max(a[5], b[5]),
		math.Max(a[6], b[6]),
	}
}

func side(b box) float64 { return math.Max(b[3]-b[0], math.Max(b[4]-b[1], b[5]-b[2])) }

// group puts views whose read boxes fit inside one cube at most share times the widest member into
// one read, so a read never grows much beyond what one view needs. Views far apart read
// separately.
func group(shots []shot) [][]shot {
	var groups [][]shot
	var boxes []box
	for _, s := range shots {
		own := ownBox(s.view)
		chosen := -1
		for g := 0; g < len(groups) && chosen < 0; g++ {
			merged := merge(boxes[g], own)
			if side(merged) <= share*merged[6]+1e-9 {
				boxes[g] = merged
				chosen = g
			}
		}
		if chosen < 0 {
			groups = append(groups, nil)
			boxes = append(boxes, own)
			chosen = len(groups) - 1
		}
		groups[chosen] = append(groups[chosen], s)
	}
	return groups
}

// reader returns a camera whose read cube covers every member's read cube.
func reader(members []shot) world.View {
	if len(members) == 1 {
		return members[0].view
	}
	b := ownBox(members[0].view)
	for _, s := range members[1:] {
		b = merge(b, ownBox(s.view))
	}
	v := members[0].view
	v.X, v.Y, v.Z = (b[0]+b[3])/2, (b[1]+b[4])/2, (b[2]+b[5])/2
	v.Yaw, v.Pitch = 0, 0
	v.Distance = side(b)/2 - 1 + 1e-6
	return v
}

// Rendering

type read struct {
	shots    []int
	tsv      string
	entities []item.Entity
}

func renderViews(source string, shots []shot, out string, sheet bool, pack, scratch string, a *assets.Assets, defaults map[string]string, worker saves.Worker, effect func(folder, chain string, w, h int, ticks []int) (map[string]any, error)) (map[string]any, error) {
	if info, err := os.Stat(out); err == nil && !info.IsDir() {
		return nil, fmt.Errorf("--out must be a directory: %s", out)
	}
	for _, input := range []string{source, pack} {
		if input == "" {
			continue
		}
		if info, err := os.Stat(input); err == nil && info.IsDir() && within(out, input) {
			return nil, fmt.Errorf("Keep --out outside the input and pack: %s", out)
		}
	}
	if info, err := os.Stat(source); err == nil && info.Mode().IsRegular() && out == source {
		return nil, errors.New("Input and output must differ")
	}

	index := map[string]int{}
	for i, s := range shots {
		index[s.name] = i
	}
	failures := map[int]string{}
	var reads []read
	var states []string
	seen := map[string]bool{}
	addStates := func(list []string) {
		for _, s := range list {
			if !seen[s] {
				seen[s] = true
				states = append(states, s)
			}
		}
	}
	n := 0
	for _, g := range group(shots) {
		pending := [][]shot{g}
		for len(pending) > 0 {
			members := pending[0]
			pending = pending[1:]
			tsv := filepath.Join(scratch, "read-"+strconv.Itoa(n)+".tsv")
			n++
			blocks, extra, entities, err := lib.read(source, tsv, reader(members), worker)
			if err == nil && len(blocks) == 0 && len(entities) == 0 {
				err = errors.New("No blocks or displays near the camera")
			}
			if err != nil {
				os.Remove(tsv)
				if len(members) > 1 {
					// A shared read can trip limits that the views alone would not, so retry them
					// one by one.
					fmt.Fprintf(stderr, "preview: batch: reading views separately: %v\n", err)
					for _, s := range members {
						pending = append(pending, []shot{s})
					}
				} else {
					failures[index[members[0].name]] = err.Error()
				}
				continue
			}
			addStates(blocks)
			addStates(extra)
			ids := make([]int, len(members))
			for i, s := range members {
				ids[i] = index[s.name]
			}
			reads = append(reads, read{ids, tsv, entities})
		}
	}
	fmt.Fprintf(stderr, "preview: batch: %d views, %d reads, %d block states\n", len(shots), len(reads), len(states))

	var baked *world.Baked
	if len(reads) > 0 {
		var err error
		if baked, err = lib.bake(a, states, defaults); err != nil {
			return nil, err
		}
	}
	done := map[int]map[string]any{}
	if err := os.MkdirAll(out, 0o755); err != nil {
		return nil, err
	}
	count := 0
	for _, r := range reads {
		// Views with the same eye and distance load the same blocks, so they share one scene.
		order := append([]int(nil), r.shots...)
		sort.SliceStable(order, func(i, j int) bool { return key(shots[order[i]].view) < key(shots[order[j]].view) })
		billboards := false
		for _, e := range r.entities {
			billboards = billboards || e.Kind == "display" && e.Billboard != "fixed"
		}
		loaded, sceneError := "", ""
		var scene *world.Scene
		first := true
		for _, i := range order {
			s := shots[i]
			count++
			fmt.Fprintf(stderr, "preview: batch: view %d/%d %s\n", count, len(shots), s.name)
			k := key(s.view)
			if billboards {
				k += "," + javaDouble(s.view.Yaw) + "," + javaDouble(s.view.Pitch)
			}
			if first || k != loaded {
				first, loaded, scene, sceneError = false, k, nil, ""
				var err error
				if err = lib.check(s.view); err == nil {
					b, props := baked, []world.Prop(nil)
					if len(r.entities) > 0 {
						b, props = lib.entities(a, baked, r.entities, s.view)
					}
					scene, err = lib.load(b, r.tsv, s.view, props)
				}
				if err != nil {
					scene, sceneError = nil, err.Error()
				}
			}
			if scene == nil {
				failures[i] = sceneError
				continue
			}
			entry, err := shoot(scene, s, out, filepath.Join(scratch, "view"), effect)
			if err != nil {
				failures[i] = err.Error()
				continue
			}
			done[i] = entry
		}
		os.Remove(r.tsv)
	}

	views := make([]any, len(shots))
	paths := make([]string, len(shots))
	rendered := false
	for i, s := range shots {
		entry, ok := done[i]
		if !ok {
			message, known := failures[i]
			if !known {
				message = "not rendered"
			}
			entry = map[string]any{"name": s.name, "error": message}
			fmt.Fprintf(stderr, "preview: batch: %s failed: %s\n", s.name, message)
		} else {
			paths[i] = entry["path"].(string)
			rendered = true
		}
		views[i] = entry
	}
	result := map[string]any{"reads": len(reads), "states": len(states), "views": views}
	if sheet && rendered {
		file := filepath.Join(out, Sheet+".png")
		names := make([]string, len(shots))
		for i, s := range shots {
			names[i] = s.name
		}
		if err := contactSheet(names, paths, file); err != nil {
			return nil, err
		}
		result["sheet"] = file
	}
	failed := len(shots) - len(done)
	result["failed"] = failed
	if failed > 0 {
		return result, fmt.Errorf("%d views failed", failed)
	}
	return result, nil
}

// within reports whether path equals dir or lies inside it.
func within(path, dir string) bool {
	rel, err := filepath.Rel(dir, path)
	return err == nil && rel != ".." && !strings.HasPrefix(rel, ".."+string(filepath.Separator)) && !filepath.IsAbs(rel)
}

func key(v world.View) string {
	return javaDouble(v.X) + "," + javaDouble(v.Y) + "," + javaDouble(v.Z) + "," + javaDouble(v.Distance)
}

func shoot(scene *world.Scene, s shot, out, folder string, effect func(folder, chain string, w, h int, ticks []int) (map[string]any, error)) (map[string]any, error) {
	v := s.view
	if err := os.RemoveAll(folder); err != nil {
		return nil, err
	}
	if err := os.MkdirAll(folder, 0o755); err != nil {
		return nil, err
	}
	defer os.RemoveAll(folder)
	picture := filepath.Join(folder, "render.png")
	base := ""
	if s.effects != "" {
		base = filepath.Join(folder, "input")
	}
	if err := lib.render(scene, v, picture, base); err != nil {
		return nil, err
	}
	entry := map[string]any{"name": s.name}
	if s.effects != "" {
		if effect == nil {
			return nil, errors.New("Post effects are unavailable")
		}
		info, err := effect(folder, s.effects, v.Width, v.Height, s.ticks)
		if err != nil {
			return nil, err
		}
		if len(s.ticks) == 1 {
			picture = filepath.Join(folder, strconv.Itoa(s.ticks[0])+".png")
		} else {
			picture = filepath.Join(folder, "sheet.png")
			if err := tickSheet(folder, s.ticks, v.Width, v.Height, picture); err != nil {
				return nil, err
			}
		}
		entry["effects"] = info["effects"]
		entry["ticks"] = s.ticks
	}
	img, err := pictures.ReadImage(picture)
	if err != nil {
		return nil, err
	}
	dest := filepath.Join(out, s.name+".png")
	if err := move(picture, dest); err != nil {
		return nil, err
	}
	entry["path"] = dest
	entry["width"] = img.Bounds().Dx()
	entry["height"] = img.Bounds().Dy()
	return entry, nil
}
