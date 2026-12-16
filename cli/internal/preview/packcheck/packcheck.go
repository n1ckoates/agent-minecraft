// Package packcheck runs cross-file checks for a resource pack layered over the vanilla client
// JAR: model inheritance and texture aliases, item and blockstate model references, sound files
// and events, and animation metadata. It reads plain files and never starts the game. The
// preview worker separately runs the client's own codecs over each file and compiles shaders.
//
// Failures are what the client would draw as the magenta and black checkerboard, play as
// silence, or refuse to load. Warnings are what may be intended, such as an unused model.
package packcheck

import (
	"bufio"
	"bytes"
	"errors"
	"fmt"
	"io/fs"
	"os"
	"regexp"
	"slices"
	"sort"
	"strings"
)

// SoundEventsFile is what the check worker writes in its directory: the built-in sound event
// identifiers from the client's registry, one per line, sorted.
const SoundEventsFile = "sound-events.txt"

// Report lists failures and warnings in the order found, without duplicates. Counts holds how
// many of the pack's own files of each kind were checked: items, blockstates, models,
// texture_metadata and sound_events. Kinds the pack lacks are absent.
type Report struct {
	Failures []string
	Warnings []string
	Counts   map[string]int
}

// ReadKnownEvents reads a SoundEventsFile, returning nil when the worker did not write one.
func ReadKnownEvents(file string) ([]string, error) {
	data, err := os.ReadFile(file)
	if errors.Is(err, fs.ErrNotExist) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	var events []string
	lines := bufio.NewScanner(bytes.NewReader(data))
	for lines.Scan() {
		if line := strings.TrimSpace(lines.Text()); line != "" {
			events = append(events, line)
		}
	}
	return events, lines.Err()
}

// Check validates pack, a directory or ZIP, over the client JAR. knownEvents are the built-in
// sound event identifiers, which live in the asset index rather than in the client JAR; with none,
// references to minecraft: events and sounds that the pack does not define only warn.
func Check(clientJar, pack string, knownEvents []string) (report Report, err error) {
	vanilla, err := openLayer(clientJar)
	if err != nil {
		return Report{}, fmt.Errorf("client JAR: %w", err)
	}
	defer vanilla.Close()
	top, err := openLayer(pack)
	if err != nil {
		return Report{}, fmt.Errorf("pack: %w", err)
	}
	defer top.Close()
	c := &checker{
		src:        &source{pack: top, vanilla: vanilla},
		failures:   newSet(),
		warnings:   newSet(),
		counts:     map[string]int{},
		modelCache: map[string]*value{},
		broken:     map[string]bool{},
		roots:      map[string]string{},
	}
	if len(knownEvents) > 0 {
		c.knownEvents = map[string]bool{}
		for _, e := range knownEvents {
			c.knownEvents[id(e)] = true
		}
	}
	defer func() {
		if r := recover(); r != nil {
			fault, ok := r.(ioFault)
			if !ok {
				panic(r)
			}
			report, err = Report{}, fault.err
		}
	}()
	c.definitions("items")
	c.definitions("blockstates")
	c.models()
	c.animations()
	c.sounds()
	return Report{Failures: c.failures.items, Warnings: c.warnings.items, Counts: c.counts}, nil
}

// ioFault aborts a check when the pack or JAR cannot be read, as opposed to holding bad data.
type ioFault struct{ err error }

type orderedSet struct {
	items []string
	seen  map[string]bool
}

func newSet() *orderedSet { return &orderedSet{items: []string{}, seen: map[string]bool{}} }

func (s *orderedSet) add(item string) bool {
	if s.seen[item] {
		return false
	}
	s.seen[item] = true
	s.items = append(s.items, item)
	return true
}

type checker struct {
	src         *source
	knownEvents map[string]bool
	failures    *orderedSet
	warnings    *orderedSet
	counts      map[string]int
	// modelCache holds each model by ID, nil when missing or broken.
	modelCache map[string]*value
	broken     map[string]bool
	// roots maps a model ID to the item or blockstate that first asked for it.
	roots     map[string]string
	rootOrder []string
	// vanillaRefs holds every model ID some model names as its parent, once needed.
	vanillaRefs map[string]bool
}

func (c *checker) fail(message string) { c.failures.add(message) }
func (c *checker) warn(message string) { c.warnings.add(message) }
func (c *checker) count(kind string)   { c.counts[kind]++ }

func (c *checker) root(model, by string) {
	if _, ok := c.roots[model]; !ok {
		c.roots[model] = by
		c.rootOrder = append(c.rootOrder, model)
	}
}

func (c *checker) read(file string) []byte {
	data, err := c.src.read(file)
	if err != nil {
		panic(ioFault{err})
	}
	return data
}

func (c *checker) list(folder, suffix string, packOnly bool) []string {
	files, err := c.src.list(folder, suffix, packOnly)
	if err != nil {
		panic(ioFault{err})
	}
	return files
}

func id(v string) string {
	if strings.Contains(v, ":") {
		return v
	}
	return "minecraft:" + v
}

// file is "ns:folder/path.ext" for an ID.
func file(folder, v, ext string) string {
	ns, p, _ := strings.Cut(id(v), ":")
	return ns + ":" + folder + "/" + p + ext
}

// strip is the ID inside "ns:folder/path.ext".
func strip(file, folder, ext string) string {
	ns, p, _ := strings.Cut(file, ":")
	return ns + ":" + p[len(folder)+1:len(p)-len(ext)]
}

var validIDPattern = regexp.MustCompile(`^[a-z0-9_.-]+:[a-z0-9_./-]+$`)

func validID(v string) bool { return validIDPattern.MatchString(id(v)) }

func bare(v string) string { return strings.TrimPrefix(v, "minecraft:") }

// parse reads a listed file as JSON. Failure to parse is an error in the data.
func (c *checker) parse(file string) (*value, error) {
	data := c.read(file)
	if data == nil {
		return nil, nil
	}
	return parseJSON(data)
}

// parseObject is parse for files that must hold an object.
func (c *checker) parseObject(file string) (*value, error) {
	json, err := c.parse(file)
	if err != nil {
		return nil, err
	}
	if !json.isObject() {
		return nil, errors.New("not an object")
	}
	return json, nil
}

// ---- item definitions and blockstates

func (c *checker) definitions(folder string) {
	for _, f := range c.list(folder, ".json", false) {
		ours := c.src.inPack(f)
		name := strip(f, folder, ".json")
		where := folder + "/" + name
		var refs []string
		json, err := c.parseObject(f)
		if err == nil {
			if folder == "items" {
				refs = itemModels(json)
			} else {
				refs, err = blockstateModels(json, ours)
			}
		}
		if err != nil {
			if ours {
				c.fail(where + ": " + err.Error())
			}
			continue
		}
		if !ours {
			// A vanilla definition still reaches a pack's replacement of a vanilla model.
			for _, ref := range refs {
				if validID(ref) {
					c.root(id(ref), where)
				}
			}
			continue
		}
		c.count(folder)
		for _, ref := range refs {
			if !validID(ref) {
				c.fail(where + " -> invalid model id '" + ref + "'")
				continue
			}
			c.root(id(ref), where)
			if !builtin(ref) && !c.src.exists(file("models", ref, ".json")) {
				c.fail(where + " -> missing model " + id(ref))
			}
		}
	}
}

// itemModels lists the model IDs in an item definition, including the base of special models.
func itemModels(json *value) []string {
	var found []string
	if json.isArray() {
		for _, item := range json.items {
			found = append(found, itemModels(item)...)
		}
	}
	if !json.isObject() {
		return found
	}
	kind := ""
	if t := json.get("type"); t.isPrimitive() {
		kind = bare(t.text)
	}
	for _, key := range json.keys {
		v := json.fields[key]
		if v.isPrimitive() && (key == "model" || kind == "special" && key == "base") {
			found = append(found, v.text)
		} else {
			found = append(found, itemModels(v)...)
		}
	}
	return found
}

// blockstateModels lists the model IDs in a blockstate file, checking its shape on the way.
func blockstateModels(json *value, strict bool) ([]string, error) {
	var found []string
	variants, multipart := json.get("variants"), json.get("multipart")
	if strict && variants == nil && multipart == nil {
		return nil, errors.New("needs 'variants' or 'multipart'")
	}
	if variants != nil {
		if !variants.isObject() {
			return nil, errors.New("'variants' must be an object")
		}
		for _, key := range variants.keys {
			if err := variant(variants.fields[key], "variant '"+key+"'", &found); err != nil {
				return nil, err
			}
		}
	}
	if multipart != nil {
		if !multipart.isArray() {
			return nil, errors.New("'multipart' must be a list")
		}
		for i, part := range multipart.items {
			if !part.has("apply") {
				return nil, fmt.Errorf("multipart entry %d needs 'apply'", i)
			}
			if err := variant(part.get("apply"), fmt.Sprintf("multipart entry %d", i), &found); err != nil {
				return nil, err
			}
		}
	}
	return found, nil
}

func variant(v *value, where string, found *[]string) error {
	options := []*value{v}
	if v.isArray() {
		options = v.items
	}
	if len(options) == 0 {
		return errors.New(where + " has no models")
	}
	for _, option := range options {
		if !option.get("model").isPrimitive() {
			return errors.New(where + " needs a 'model' string")
		}
		*found = append(*found, option.get("model").text)
	}
	return nil
}

// ---- models

func builtin(v string) bool { return strings.HasPrefix(bare(id(v)), "builtin/") }

// model returns a model by ID, or nil when it is missing or broken. A broken pack model fails.
func (c *checker) model(name string) *value {
	key := id(name)
	if json, ok := c.modelCache[key]; ok {
		return json
	}
	f := file("models", key, ".json")
	data, err := c.src.read(f)
	var json *value
	if err == nil && data != nil {
		json, err = parseJSON(data)
		if err == nil && !json.isObject() {
			err = errors.New("not an object")
		}
	}
	if err != nil {
		json = nil
		c.broken[key] = true
		if c.src.inPack(f) {
			c.fail("models/" + key + ": " + err.Error())
		}
	}
	c.modelCache[key] = json
	return json
}

func parent(model *value) string {
	if p := model.get("parent"); p.isPrimitive() {
		return id(p.text)
	}
	return ""
}

// chain is a model and its ancestors, nearest first, ending before any builtin parent.
type chain struct {
	ids     []string
	models  []*value
	builtin string
	problem string
}

func (c *checker) chain(start string) chain {
	var ch chain
	for at := id(start); at != ""; {
		if builtin(at) {
			ch.builtin = at
			return ch
		}
		if seen := slices.Index(ch.ids, at); seen >= 0 {
			// Start the loop at its first ID alphabetically, so it reads the same from any member.
			loop := slices.Clone(ch.ids[seen:])
			first := slices.Index(loop, slices.Min(loop))
			loop = append(loop[first:], loop[:first]...)
			loop = append(loop, loop[0])
			ch.problem = "parent cycle " + strings.Join(loop, " -> ")
			return ch
		}
		json := c.model(at)
		if json == nil {
			switch {
			case c.broken[at]:
				ch.problem = "invalid ancestor " + at
			case len(ch.ids) == 0:
				ch.problem = "missing model " + at
			default:
				ch.problem = "missing parent " + at
			}
			return ch
		}
		ch.ids = append(ch.ids, at)
		ch.models = append(ch.models, json)
		at = parent(json)
	}
	return ch
}

func (c *checker) models() {
	parents := map[string]bool{}
	var ours []string
	for _, f := range c.list("models", ".json", false) {
		// Vanilla models matter only as parents of pack models, and those load on demand.
		if !c.src.inPack(f) {
			continue
		}
		name := strip(f, "models", ".json")
		ours = append(ours, name)
		json := c.model(name)
		if json == nil {
			continue
		}
		c.count("models")
		if p := json.get("parent"); p != nil && !(p.isPrimitive() && validID(p.text)) {
			c.fail("models/" + name + ": invalid parent " + p.String())
		} else if parent(json) != "" {
			parents[parent(json)] = true
		}
		c.literals(name, json)
	}
	reported := map[string]bool{}
	for _, name := range ours {
		ch := c.chain(name)
		if ch.problem != "" && !reported[ch.problem] {
			reported[ch.problem] = true
			c.fail("models/" + name + " -> " + ch.problem)
		}
	}
	for _, name := range c.rootOrder {
		if builtin(name) {
			continue
		}
		ch := c.chain(name)
		if ch.problem != "" {
			if len(ch.ids) > 0 && !reported[ch.problem] && c.touchesPack(ch) {
				reported[ch.problem] = true
				c.fail("models/" + name + " -> " + ch.problem)
			}
			continue
		}
		if c.touchesPack(ch) {
			c.textures(name, ch, true, c.roots[name])
		}
	}
	for _, name := range ours {
		if _, used := c.roots[name]; used || parents[name] || c.vanillaParent(name) {
			continue
		}
		if ch := c.chain(name); ch.problem == "" {
			c.textures(name, ch, false, "")
		}
	}
}

// vanillaParent is whether a pack model replaces a vanilla template that other models inherit
// from.
func (c *checker) vanillaParent(name string) bool {
	if !strings.HasPrefix(name, "minecraft:") {
		return false
	}
	if c.vanillaRefs == nil {
		c.vanillaRefs = map[string]bool{}
		for _, f := range c.list("models", ".json", false) {
			if json := c.model(strip(f, "models", ".json")); json != nil && parent(json) != "" {
				c.vanillaRefs[parent(json)] = true
			}
		}
	}
	return c.vanillaRefs[name]
}

func (c *checker) touchesPack(ch chain) bool {
	for _, m := range ch.ids {
		if c.src.inPack(file("models", m, ".json")) {
			return true
		}
	}
	return false
}

// literals fails textures a model names directly that do not exist, used or not.
func (c *checker) literals(name string, json *value) {
	textures := json.get("textures")
	if textures == nil {
		return
	}
	if !textures.isObject() {
		c.fail("models/" + name + ": 'textures' must be an object")
		return
	}
	for _, slot := range textures.keys {
		v, ok := sprite(textures.fields[slot])
		switch {
		case !ok:
			c.fail("models/" + name + ": texture '" + slot + `' must be a string or {"sprite": ...}`)
		case strings.HasPrefix(v, "#"):
		case !validID(v):
			c.fail("models/" + name + ": texture '" + slot + "' has invalid id '" + v + "'")
		case !c.src.exists(file("textures", v, ".png")):
			c.fail("models/" + name + " -> missing texture " + id(v))
		}
	}
}

func sprite(v *value) (string, bool) {
	if v.isString() {
		return v.text, true
	}
	if s := v.get("sprite"); s.isPrimitive() {
		return s.text, true
	}
	return "", false
}

// textures resolves every slot a model's faces or generated layers draw with. Unresolved slots
// draw the checkerboard. A reachable model fails; an unused one only warns, as it may be a
// template.
func (c *checker) textures(name string, ch chain, reachable bool, usedBy string) {
	slots := map[string]*value{}
	var slotOrder []string
	var elements *value
	for _, m := range ch.models {
		if t := m.get("textures"); t.isObject() {
			for _, key := range t.keys {
				if _, ok := slots[key]; !ok {
					slots[key] = t.fields[key]
					slotOrder = append(slotOrder, key)
				}
			}
		}
		if e := m.get("elements"); elements == nil && e.isArray() {
			elements = e
		}
	}
	used := map[string]string{}
	var usedOrder []string
	use := func(slot, how string) {
		if _, ok := used[slot]; !ok {
			usedOrder = append(usedOrder, slot)
		}
		used[slot] = how
	}
	if elements != nil {
		for _, e := range elements.items {
			faces := e.get("faces")
			if !faces.isObject() {
				continue
			}
			for _, face := range faces.keys {
				texture := faces.fields[face].get("texture")
				if !texture.isPrimitive() {
					continue
				}
				// The client strips one leading '#': "sheet" and "#sheet" mean the same slot.
				slot := strings.TrimPrefix(texture.text, "#")
				if _, ok := used[slot]; !ok {
					use(slot, face+" face")
				}
			}
		}
	} else if ch.builtin == "minecraft:builtin/generated" {
		for i := 0; ; i++ {
			slot := fmt.Sprintf("layer%d", i)
			if _, ok := slots[slot]; !ok {
				break
			}
			use(slot, "generated layer")
		}
	}
	where := "models/" + name
	if !reachable {
		where += " (unused by any item or blockstate)"
	}
	suffix := ""
	if usedBy != "" {
		suffix = ", used by " + usedBy
	}
	for _, slot := range usedOrder {
		if problem := c.resolve(slots, slot); problem != "" {
			message := where + " -> " + used[slot] + " texture #" + slot + " " + problem + suffix
			if reachable {
				c.fail(message)
			} else {
				c.warn(message)
			}
		}
	}
	if !reachable {
		return
	}
	for _, slot := range slotOrder {
		if _, ok := used[slot]; ok || slots[slot].isNull() {
			continue
		}
		if problem := c.resolve(slots, slot); problem != "" {
			c.warn(where + " -> texture #" + slot + " " + problem + suffix)
		}
	}
}

// resolve is "" when the slot leads to a texture that exists, else why it shows the
// checkerboard.
func (c *checker) resolve(slots map[string]*value, slot string) string {
	var path []string
	at := "#" + slot
	for strings.HasPrefix(at, "#") {
		key := at[1:]
		if slices.Contains(path, key) {
			path = append(path, key)
			return "is an alias cycle #" + strings.Join(path, " -> #")
		}
		path = append(path, key)
		next, ok := slots[key]
		if !ok {
			if len(path) == 1 {
				return "is not defined (checkerboard)"
			}
			return "leads to undefined #" + key + " (checkerboard)"
		}
		if at, ok = sprite(next); !ok {
			return "has an invalid value"
		}
	}
	if !validID(at) {
		return "names invalid texture id '" + at + "'"
	}
	if !c.src.exists(file("textures", at, ".png")) {
		return "names missing texture " + id(at)
	}
	return ""
}

// ---- texture metadata

func (c *checker) animations() {
	for _, f := range c.list("textures", ".png.mcmeta", true) {
		name := strip(f, "textures", ".png.mcmeta")
		where := "textures/" + name + ".png.mcmeta"
		c.count("texture_metadata")
		meta, err := c.parseObject(f)
		if err != nil {
			c.fail(where + ": " + err.Error())
			continue
		}
		png, err := c.src.head(file("textures", name, ".png"), 24)
		if err != nil {
			panic(ioFault{err})
		}
		if png == nil {
			c.warn(where + ": no matching texture")
			continue
		}
		w, h, ok := pngSize(png)
		if !ok {
			c.fail("textures/" + name + ".png: not a PNG")
			continue
		}
		if a := meta.get("animation"); a != nil {
			for _, problem := range animation(a, w, h) {
				c.fail(where + ": " + problem)
			}
		}
	}
}

var pngMagic = []byte{0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n'}

// pngSize reads the width and height from a PNG's IHDR chunk.
func pngSize(png []byte) (w, h int, ok bool) {
	if len(png) < 24 || !bytes.Equal(png[:8], pngMagic) || string(png[12:16]) != "IHDR" {
		return 0, 0, false
	}
	at := func(i int) int {
		return int(int32(uint32(png[i])<<24 | uint32(png[i+1])<<16 | uint32(png[i+2])<<8 | uint32(png[i+3])))
	}
	return at(16), at(20), true
}

// animation lists what the client's sprite loader would reject in an animation section for a
// w×h image.
func animation(section *value, w, h int) []string {
	if !section.isObject() {
		return []string{"'animation' must be an object"}
	}
	problems := []string{}
	fw, hasW := positive(section, "width", &problems)
	fh, hasH := positive(section, "height", &problems)
	positive(section, "frametime", &problems)
	if i := section.get("interpolate"); i != nil && !i.isBool() {
		problems = append(problems, "'interpolate' must be true or false")
	}
	if len(problems) > 0 {
		return problems
	}
	frameW, frameH := min(w, h), min(w, h)
	if hasW {
		frameW = fw
	} else if hasH {
		frameW = w
	}
	if hasH {
		frameH = fh
	} else if hasW {
		frameH = h
	}
	if frameW == 0 || frameH == 0 || w%frameW != 0 || h%frameH != 0 {
		return []string{fmt.Sprintf("image %dx%d is not a multiple of frame size %dx%d", w, h, frameW, frameH)}
	}
	frames := w / frameW * (h / frameH)
	list := section.get("frames")
	if list == nil {
		return problems
	}
	if !list.isArray() {
		return []string{"'frames' must be a list"}
	}
	for i, f := range list.items {
		index := f
		if f.isObject() {
			index = f.get("index")
			positive(f, "time", &problems)
		}
		switch {
		case !index.isNumber() || !index.integral():
			problems = append(problems, fmt.Sprintf("frame %d needs an integer index", i))
		case index.int() < 0 || index.int() >= frames:
			problems = append(problems, fmt.Sprintf("frame %d index %d is outside 0..%d", i, index.int(), frames-1))
		}
	}
	return problems
}

// positive reads an optional positive integer field, noting a problem when it is something else.
func positive(o *value, key string, problems *[]string) (int, bool) {
	v := o.get(key)
	if v == nil {
		return 0, false
	}
	if v.isNumber() && v.integral() && v.float() >= 1 {
		return v.int(), true
	}
	*problems = append(*problems, "'"+key+"' must be a positive integer, not "+v.String())
	return 0, false
}

// ---- sounds

func (c *checker) sounds() {
	namespaces, err := c.src.pack.namespaces()
	if err != nil {
		panic(ioFault{err})
	}
	sort.Strings(namespaces)
	files := map[string]*value{}
	var order []string
	events := map[string]bool{}
	for _, ns := range namespaces {
		f := ns + ":sounds.json"
		if !c.src.inPack(f) {
			continue
		}
		json, err := c.parseObject(f)
		if err != nil {
			c.fail(f + ": " + err.Error())
			continue
		}
		files[ns] = json
		order = append(order, ns)
		for _, key := range json.keys {
			events[ns+":"+key] = true
		}
	}
	unverified := map[string]bool{}
	for _, ns := range order {
		json := files[ns]
		for _, key := range json.keys {
			where := ns + ":sounds.json " + key
			c.count("sound_events")
			if !validID(ns + ":" + key) {
				c.fail(where + ": invalid event name")
			}
			e := json.fields[key]
			if !e.isObject() {
				c.fail(where + ": must be an object")
				continue
			}
			if r := e.get("replace"); r != nil && !r.isBool() {
				c.fail(where + ": 'replace' must be true or false")
			}
			if s := e.get("subtitle"); s != nil && !s.isString() {
				c.fail(where + ": 'subtitle' must be a string")
			}
			list := e.get("sounds")
			if list == nil {
				continue
			}
			if !list.isArray() {
				c.fail(where + ": 'sounds' must be a list")
				continue
			}
			for _, s := range list.items {
				c.sound(where, s, events, unverified)
			}
		}
	}
	if len(unverified) > 0 {
		names := make([]string, 0, len(unverified))
		for name := range unverified {
			names = append(names, name)
		}
		sort.Strings(names)
		c.warn("not verified, as built-in sounds are not in the client JAR: " + strings.Join(names, ", "))
	}
}

func (c *checker) sound(where string, s *value, events, unverified map[string]bool) {
	var name string
	kind := "file"
	switch {
	case s.isString():
		name = s.text
	case s.isObject():
		if !s.get("name").isString() {
			c.fail(where + ": sound entry needs a 'name' string")
			return
		}
		name = s.get("name").text
		if t := s.get("type"); t != nil {
			kind = ""
			if t.isPrimitive() {
				kind = t.text
			}
			if kind != "file" && kind != "event" {
				c.fail(where + ": " + name + " has type " + t.String() + `; use "file" or "event"`)
				return
			}
		}
		for _, key := range []string{"preload", "stream"} {
			if v := s.get(key); v != nil && !v.isBool() {
				c.fail(where + ": " + name + " '" + key + "' must be true or false")
			}
		}
		for _, key := range []string{"weight", "attenuation_distance"} {
			if v := s.get(key); v != nil && !(v.isNumber() && v.integral()) {
				c.fail(where + ": " + name + " '" + key + "' must be an integer")
			}
		}
	default:
		c.fail(where + ": sound entry must be a name or an object")
		return
	}
	if !validID(name) {
		c.fail(where + ": invalid sound name '" + name + "'")
		return
	}
	full := id(name)
	if kind == "event" {
		if events[full] || c.knownEvents[full] {
			return
		}
		// Some built-in events exist only in the asset index's sounds.json.
		if strings.HasPrefix(full, "minecraft:") {
			unverified["event "+full] = true
		} else {
			c.fail(where + " -> missing sound event " + full)
		}
		return
	}
	if c.src.exists(file("sounds", full, ".ogg")) {
		return
	}
	// Built-in sounds live in the asset index, not in the client JAR.
	if strings.HasPrefix(full, "minecraft:") {
		unverified[full] = true
	} else {
		c.fail(where + " -> missing sound file " + file("sounds", full, ".ogg"))
	}
}
