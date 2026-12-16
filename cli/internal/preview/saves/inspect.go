package saves

import (
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
)

// options keeps --name value pairs in the order given.
type options struct {
	keys   []string
	values map[string]string
}

func (o *options) remove(key string) (string, bool) {
	value, ok := o.values[key]
	if ok {
		delete(o.values, key)
		for i, k := range o.keys {
			if k == key {
				o.keys = append(o.keys[:i], o.keys[i+1:]...)
				break
			}
		}
	}
	return value, ok
}

func (o *options) empty() bool { return len(o.keys) == 0 }

// parse splits the arguments after the command. Anything not starting with -- is positional, so
// negative coordinates stay values.
func parse(args []string, command string) ([]string, *options, error) {
	if len(args) == 0 || args[0] != command {
		return nil, nil, errors.New(Help)
	}
	var positional []string
	opts := &options{values: map[string]string{}}
	for i := 1; i < len(args); i++ {
		arg := args[i]
		if !strings.HasPrefix(arg, "--") {
			positional = append(positional, arg)
			continue
		}
		if i++; i == len(args) {
			return nil, nil, errors.New("Missing value after " + arg)
		}
		key := arg[2:]
		if _, dup := opts.values[key]; dup {
			return nil, nil, errors.New("Duplicate " + arg)
		}
		opts.keys = append(opts.keys, key)
		opts.values[key] = args[i]
	}
	return positional, opts, nil
}

// Inspect reports the exact stored block state at one position: args are inspect INPUT X Y Z.
// Saved worlds use absolute coordinates and also report the chunk, light, biome and block
// entity; exports use their own. defaults maps a vanilla block path such as oak_stairs to its
// default properties, as facing=north,half=bottom, to fill in what a palette omits.
func Inspect(args []string, worker Worker, defaults map[string]string) (map[string]any, error) {
	positional, opts, err := parse(args, "inspect")
	if err != nil {
		return nil, err
	}
	if len(positional) != 4 {
		return nil, errors.New("inspect needs INPUT X Y Z\n" + Help)
	}
	if !opts.empty() {
		return nil, errors.New("Unknown option for inspect: --" + opts.keys[0])
	}
	input, err := inputPath(positional[0])
	if err != nil {
		return nil, err
	}
	var xyz [3]int
	for i, name := range []string{"X", "Y", "Z"} {
		if xyz[i], err = integer(positional[i+1], name); err != nil {
			return nil, err
		}
	}
	x, y, z := xyz[0], xyz[1], xyz[2]
	result := map[string]any{"command": "inspect", "input": input, "x": x, "y": y, "z": z}
	if isWorld(input) {
		err = inspectWorld(input, x, y, z, result, worker, defaults)
	} else {
		err = inspectExport(input, x, y, z, result, worker, defaults)
	}
	if err != nil {
		return nil, err
	}
	return result, nil
}

func inspectWorld(input string, x, y, z int, result map[string]any, worker Worker, defaults map[string]string) error {
	cx, cz := x>>4, z>>4
	region := fmt.Sprintf("r.%d.%d.mca", cx>>5, cz>>5)
	chunk := map[string]any{"x": cx, "z": cz, "region": region}
	result["chunk"] = chunk
	if worker == nil {
		return errors.New("reading " + input + " needs the Java save worker")
	}
	var cell cellResult
	if err := worker(cellRequest{"cell", input, x, y, z}, &cell); err != nil {
		return err
	}
	data := cell.Chunk
	if data == nil {
		file := input
		if !isRegular(input) {
			file = filepath.Join(regionDirectory(input), region)
		}
		if !isRegular(file) || filepath.Base(file) != region {
			absent(result, "region file "+region+" is not in the input")
		} else {
			absent(result, fmt.Sprintf("chunk %d,%d is not saved", cx, cz))
		}
		return nil
	}
	chunk["status"] = data.Status
	if data.Status != "" && data.Status != "minecraft:full" {
		result["warning"] = "chunk is not fully generated; blocks may change when it loads"
	}
	found := false
	lowest, highest := int(^uint(0)>>1), -int(^uint(0)>>1)-1
	for _, sy := range data.Sections {
		lowest, highest = min(lowest, sy*16), max(highest, sy*16+15)
		found = found || sy == y>>4
	}
	if !found {
		if lowest > highest {
			absent(result, "chunk has no block sections")
		} else {
			absent(result, fmt.Sprintf("Y is outside the saved block sections (%d to %d)", lowest, highest))
		}
		return nil
	}
	if err := state(result, data.Stored, defaults); err != nil {
		return err
	}
	light := map[string]any{"block": nil, "sky": nil}
	if data.BlockLight != nil {
		light["block"] = *data.BlockLight
	}
	if data.SkyLight != nil {
		light["sky"] = *data.SkyLight
	}
	result["light"] = light
	if data.Biome != "" {
		result["biome"] = data.Biome
	}
	if n := len(data.BlockEntities); n > 0 {
		e := data.BlockEntities[n-1]
		result["blockEntity"] = map[string]any{"id": e.ID, "snbt": e.SNBT}
	}
	return nil
}

func inspectExport(input string, x, y, z int, result map[string]any, worker Worker, defaults map[string]string) error {
	found := ""
	coverage, err := scan(input, [6]int{x, y, z, x, y, z}, worker, func(_, _, _ int, state string, _ int) error {
		found = state
		return nil
	})
	if err != nil {
		return err
	}
	if size := coverage.size; size != nil && (x < 0 || y < 0 || z < 0 || x >= size[0] || y >= size[1] || z >= size[2]) {
		absent(result, fmt.Sprintf("outside the export's %dx%dx%d bounds from 0,0,0", size[0], size[1], size[2]))
		return nil
	}
	stored := found
	if stored == "" {
		stored = "minecraft:air"
		if strings.HasSuffix(input, ".nbt") {
			stored = "minecraft:structure_void"
		}
	}
	if err := state(result, stored, defaults); err != nil {
		return err
	}
	if found == "" && strings.HasSuffix(input, ".tsv") {
		result["note"] = "not listed in the TSV, so treated as air"
	}
	return nil
}

func absent(result map[string]any, reason string) {
	result["status"] = "absent"
	result["state"] = nil
	result["reason"] = reason
}

// state reports the stored text and the full state, filling properties a palette may omit.
func state(result map[string]any, stored string, defaults map[string]string) error {
	block, given := stored, map[string]string{}
	if open := strings.IndexByte(stored, '['); open >= 0 {
		block = stored[:open]
		if !strings.HasSuffix(stored, "]") {
			return errors.New("Malformed block state: " + stored)
		}
		given = pairs(stored[open+1 : len(stored)-1])
	}
	all := map[string]string{}
	if name, ok := strings.CutPrefix(block, "minecraft:"); ok {
		all = pairs(defaults[name])
	}
	for k, v := range given {
		all[k] = v
	}
	keys := make([]string, 0, len(all))
	for k := range all {
		keys = append(keys, k)
	}
	sort.Strings(keys)
	full := block
	if len(keys) > 0 {
		joined := make([]string, len(keys))
		for i, k := range keys {
			joined[i] = k + "=" + all[k]
		}
		full += "[" + strings.Join(joined, ",") + "]"
	}
	if air(stored) {
		result["status"] = "air"
	} else {
		result["status"] = "block"
	}
	result["state"] = full
	if full != stored {
		result["stored"] = stored
	}
	result["block"] = block
	properties := map[string]any{}
	for k, v := range all {
		properties[k] = v
	}
	result["properties"] = properties
	var defaulted []string
	for _, k := range keys {
		if _, ok := given[k]; !ok {
			defaulted = append(defaulted, k)
		}
	}
	if len(defaulted) > 0 {
		result["defaulted"] = defaulted
	}
	return nil
}

func pairs(text string) map[string]string {
	out := map[string]string{}
	for _, pair := range strings.Split(text, ",") {
		if eq := strings.IndexByte(pair, '='); eq > 0 {
			out[pair[:eq]] = pair[eq+1:]
		}
	}
	return out
}

// ---------------------------------------------------------------- values

func inputPath(value string) (string, error) {
	path, err := filepath.Abs(value)
	if err != nil {
		return "", err
	}
	if _, err := os.Stat(path); err != nil {
		return "", errors.New("Missing input: " + path)
	}
	return path, nil
}

func integer(value, name string) (int, error) {
	n, err := strconv.ParseInt(value, 10, 32)
	if err != nil {
		return 0, fmt.Errorf("%s must be an integer block coordinate: %s", name, value)
	}
	return int(n), nil
}

func bounded(value string, present bool, fallback, low, high int, name string) (int, error) {
	if !present {
		return fallback, nil
	}
	n, err := integer(value, name)
	if err != nil {
		return 0, err
	}
	if n < low || n > high {
		return 0, fmt.Errorf("%s must be %d..%d", name, low, high)
	}
	return n, nil
}

func pair(value, name string) ([2]int, error) {
	parts := strings.Split(value, ",")
	if len(parts) != 2 {
		return [2]int{}, errors.New(name + " expects X,Z")
	}
	var out [2]int
	for i, part := range parts {
		n, err := integer(strings.TrimFunc(part, func(r rune) bool { return r <= ' ' }), name)
		if err != nil {
			return [2]int{}, err
		}
		out[i] = n
	}
	return out, nil
}
