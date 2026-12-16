// Package saves reads blocks and entities from saved worlds, region files, structures, schematics
// and TSV block lists, and answers read-only questions about them: the exact state at one
// position (Inspect) and top-down floor plans (Slice).
//
// TSV block lists are read natively. Everything stored as Minecraft NBT goes through a Worker,
// which runs the Java SaveWorker so that the game's own NBT and chunk compression code reads it.
package saves

import (
	"bufio"
	"bytes"
	"errors"
	"fmt"
	"io"
	"math"
	"os"
	"path/filepath"
	"regexp"
	"sort"
	"strconv"
	"strings"
	"unicode"
	"unicode/utf16"

	"github.com/n1ckoates/agent-minecraft/cli/internal/preview/item"
	"github.com/n1ckoates/agent-minecraft/cli/internal/preview/world"
)

// Worker sends one request to the Java SaveWorker and decodes its JSON result into result, a
// pointer. The caller marshals request as the worker's stdin and returns the worker's error
// message, if any, as the error.
type Worker func(request, result any) error

// Help describes the inspect and slice commands.
const Help = `  inspect INPUT X Y Z   exact stored block state, light, biome and block entity
  slice INPUT --y Y --out OUT.png [--from X,Z --to X,Z | --center X,Z --radius R]
        [--depth 8] [--scale 1..64] [--pack DIR_OR_ZIP]
        Top-down plan of layer Y, north up. Air shows what is up to --depth below.
`

const (
	maxBlocks = 5_000_000
	maxStates = 65536
)

// area is the camera position and radius a read covers, as the Java worker names them.
type area struct {
	X        float64 `json:"x"`
	Y        float64 `json:"y"`
	Z        float64 `json:"z"`
	Distance float64 `json:"distance"`
}

type readRequest struct {
	Op    string `json:"op"`
	Input string `json:"input"`
	TSV   string `json:"tsv"`
	View  area   `json:"view"`
}

type readResult struct {
	States       []string       `json:"states"`
	EntityStates []string       `json:"entityStates"`
	Entities     []item.Entity  `json:"entities"`
	Skipped      map[string]int `json:"skipped"`
}

type scanRequest struct {
	Op    string `json:"op"`
	Input string `json:"input"`
	Box   [6]int `json:"box"`
	TSV   string `json:"tsv,omitempty"`
}

type scanResult struct {
	World  bool              `json:"world"`
	Chunks map[string]string `json:"chunks"`
	Size   []int             `json:"size"`
	Extent []int             `json:"extent"`
}

type cellRequest struct {
	Op    string `json:"op"`
	Input string `json:"input"`
	X     int    `json:"x"`
	Y     int    `json:"y"`
	Z     int    `json:"z"`
}

type cellResult struct {
	Chunk *struct {
		Status        string `json:"status"`
		Sections      []int  `json:"sections"`
		Stored        string `json:"stored"`
		BlockLight    *int   `json:"blockLight"`
		SkyLight      *int   `json:"skyLight"`
		Biome         string `json:"biome"`
		BlockEntities []struct {
			ID   string `json:"id"`
			SNBT string `json:"snbt"`
		} `json:"blockEntities"`
	} `json:"chunk"`
}

// Read writes the non-air blocks within view.Distance + 1 of the eye on every axis to tsv as
// x, y, z, state and light rows, and returns their distinct states in first-seen order. For
// saved worlds and structures it also returns the entities a still picture can show, within the
// same horizontal and vertical distance, and the extra block states those entities need. TSV
// inputs have no entities and need no worker.
func Read(input, tsv string, view world.View, worker Worker) (states []string, entityStates []string, entities []item.Entity, err error) {
	if !needsWorker(input) {
		states, err = readTSV(input, tsv, view)
		return states, []string{}, []item.Entity{}, err
	}
	if worker == nil {
		return nil, nil, nil, errors.New("reading " + input + " needs the Java save worker")
	}
	in, err := filepath.Abs(input)
	if err != nil {
		return nil, nil, nil, err
	}
	out, err := filepath.Abs(tsv)
	if err != nil {
		return nil, nil, nil, err
	}
	var result readResult
	err = worker(readRequest{"read", in, out, area{view.X, view.Y, view.Z, view.Distance}}, &result)
	if err != nil {
		return nil, nil, nil, err
	}
	if len(result.Skipped) > 0 {
		fmt.Fprintln(os.Stderr, "preview: entities not drawn: "+javaMap(result.Skipped))
	}
	if len(result.Entities) > 0 {
		fmt.Fprintf(os.Stderr, "preview: %d entities in range\n", len(result.Entities))
	}
	if result.States == nil {
		result.States = []string{}
	}
	if result.EntityStates == nil {
		result.EntityStates = []string{}
	}
	if result.Entities == nil {
		result.Entities = []item.Entity{}
	}
	return result.States, result.EntityStates, result.Entities, nil
}

// javaMap formats counts as Java prints a sorted map: {a=1, b=2}.
func javaMap(counts map[string]int) string {
	keys := make([]string, 0, len(counts))
	for k := range counts {
		keys = append(keys, k)
	}
	sort.Strings(keys)
	parts := make([]string, len(keys))
	for i, k := range keys {
		parts[i] = k + "=" + strconv.Itoa(counts[k])
	}
	return "{" + strings.Join(parts, ", ") + "}"
}

func readTSV(input, tsv string, view world.View) ([]string, error) {
	out, err := os.Create(tsv)
	if err != nil {
		return nil, err
	}
	w := bufio.NewWriter(out)
	d := view.Distance
	f := newFilter(
		[3]float64{view.X - d - 1, view.Y - d - 1, view.Z - d - 1},
		[3]float64{view.X + d + 1, view.Y + d + 1, view.Z + d + 1},
		func(x, y, z int, state string, light int) error {
			_, err := fmt.Fprintf(w, "%d\t%d\t%d\t%s\t%d\n", x, y, z, state, light)
			return err
		})
	err = f.tsv(input)
	if err == nil {
		err = w.Flush()
	}
	if cerr := out.Close(); err == nil {
		err = cerr
	}
	if err != nil {
		return nil, err
	}
	return f.states, nil
}

// needsWorker reports whether input is stored as NBT: a world, dimension or region folder, a
// region file, a structure or a schematic.
func needsWorker(input string) bool {
	return isWorld(input) || strings.HasSuffix(input, ".nbt") || strings.HasSuffix(input, ".schem")
}

func isWorld(input string) bool {
	return isDir(input) || strings.HasSuffix(input, ".mca")
}

func isDir(path string) bool {
	info, err := os.Stat(path)
	return err == nil && info.IsDir()
}

func isRegular(path string) bool {
	info, err := os.Stat(path)
	return err == nil && info.Mode().IsRegular()
}

// regionDirectory is the folder of r.X.Z.mca files a world, dimension or region input refers to.
func regionDirectory(input string) string {
	if isRegular(input) {
		return filepath.Dir(input)
	}
	if dir := filepath.Join(input, "dimensions/minecraft/overworld/region"); isDir(dir) {
		return dir
	}
	if dir := filepath.Join(input, "region"); isDir(dir) {
		return dir
	}
	return input
}

var regionName = regexp.MustCompile(`^r\.(-?\d+)\.(-?\d+)\.mca$`)

// regions returns the region coordinate range as minX, minZ, maxX, maxZ, or nil.
func regions(input string) ([]int, error) {
	var names []string
	if isRegular(input) {
		names = []string{filepath.Base(input)}
	} else {
		entries, err := os.ReadDir(regionDirectory(input))
		if err != nil {
			return nil, err
		}
		for _, e := range entries {
			names = append(names, e.Name())
		}
	}
	r := []int{math.MaxInt32, math.MaxInt32, math.MinInt32, math.MinInt32}
	for _, name := range names {
		m := regionName.FindStringSubmatch(name)
		if m == nil {
			continue
		}
		rx, err := strconv.ParseInt(m[1], 10, 32)
		if err != nil {
			return nil, fmt.Errorf("For input string: %q", m[1])
		}
		rz, err := strconv.ParseInt(m[2], 10, 32)
		if err != nil {
			return nil, fmt.Errorf("For input string: %q", m[2])
		}
		r[0], r[1] = min(r[0], int(rx)), min(r[1], int(rz))
		r[2], r[3] = max(r[2], int(rx)), max(r[3], int(rz))
	}
	if r[0] > r[2] {
		return nil, nil
	}
	return r, nil
}

// ---------------------------------------------------------------- blocks

type sink func(x, y, z int, state string, light int) error

// filter keeps the non-air blocks inside a box and checks their states, as the Java reader does.
type filter struct {
	low, high [3]float64
	sink      sink
	states    []string
	seen      map[string]bool
	count     int
}

func newFilter(low, high [3]float64, s sink) *filter {
	return &filter{low: low, high: high, sink: s, seen: map[string]bool{}}
}

func (f *filter) block(x, y, z int, state string, light int) error {
	if float64(x) < f.low[0] || float64(x) > f.high[0] ||
		float64(y) < f.low[1] || float64(y) > f.high[1] ||
		float64(z) < f.low[2] || float64(z) > f.high[2] {
		return nil
	}
	if air(state) {
		return nil
	}
	if f.count++; f.count > maxBlocks {
		return errors.New("Scene exceeds five million blocks. Reduce --distance, the area or --depth.")
	}
	if !f.seen[state] {
		f.seen[state] = true
		f.states = append(f.states, state)
		if blank(state) || strings.IndexFunc(state, javaSpace) >= 0 || javaLength(state) > 2048 {
			return errors.New("Invalid block state: " + state)
		}
		if len(f.states) > maxStates {
			return errors.New("Too many different block states")
		}
	}
	if f.sink == nil {
		return nil
	}
	return f.sink(x, y, z, state, light)
}

func air(state string) bool {
	switch state {
	case "minecraft:air", "minecraft:cave_air", "minecraft:void_air", "minecraft:structure_void":
		return true
	}
	return false
}

// tsv reads a block list: tab-separated x, y, z, state and optional light 0..15. Blank lines and
// lines starting with # are skipped.
func (f *filter) tsv(file string) error {
	in, err := os.Open(file)
	if err != nil {
		return err
	}
	defer in.Close()
	return eachLine(in, func(number int, line string) error {
		if blank(line) || strings.HasPrefix(line, "#") {
			return nil
		}
		x, y, z, state, light, ok := parseRow(line)
		if !ok {
			return fmt.Errorf("%s:%d expected tab-separated x, y, z, state and optional light 0..15", file, number)
		}
		return f.block(x, y, z, state, light)
	})
}

func parseRow(line string) (x, y, z int, state string, light int, ok bool) {
	row := strings.Split(line, "\t")
	if len(row) != 4 && len(row) != 5 {
		return
	}
	if len(row) == 5 {
		n, err := strconv.ParseInt(row[4], 10, 32)
		if err != nil {
			return
		}
		light = int(n)
	}
	if light < 0 || light > 15 || blank(row[3]) {
		return
	}
	var xyz [3]int
	for i := range xyz {
		n, err := strconv.ParseInt(row[i], 10, 32)
		if err != nil {
			return
		}
		xyz[i] = int(n)
	}
	return xyz[0], xyz[1], xyz[2], row[3], light, true
}

// eachLine splits text at \n, \r or \r\n, like Java's readLine, numbering lines from 1.
func eachLine(r io.Reader, line func(number int, text string) error) error {
	scanner := bufio.NewScanner(r)
	scanner.Buffer(make([]byte, 64<<10), math.MaxInt32)
	scanner.Split(func(data []byte, atEOF bool) (int, []byte, error) {
		if i := bytes.IndexAny(data, "\r\n"); i >= 0 {
			if data[i] == '\n' {
				return i + 1, data[:i], nil
			}
			if i+1 < len(data) {
				if data[i+1] == '\n' {
					return i + 2, data[:i], nil
				}
				return i + 1, data[:i], nil
			}
			if atEOF {
				return i + 1, data[:i], nil
			}
			return 0, nil, nil
		}
		if atEOF && len(data) > 0 {
			return len(data), data, nil
		}
		return 0, nil, nil
	})
	number := 0
	for scanner.Scan() {
		number++
		if err := line(number, scanner.Text()); err != nil {
			return err
		}
	}
	return scanner.Err()
}

// javaSpace matches Java's Character.isWhitespace.
func javaSpace(r rune) bool {
	switch r {
	case '\t', '\n', '\v', '\f', '\r', 0x1c, 0x1d, 0x1e, 0x1f:
		return true
	case 0xa0, 0x2007, 0x202f:
		return false
	}
	return unicode.In(r, unicode.Zs, unicode.Zl, unicode.Zp)
}

func blank(s string) bool {
	return strings.TrimFunc(s, javaSpace) == ""
}

// javaLength counts UTF-16 code units, as Java's String.length does.
func javaLength(s string) int {
	n := 0
	for _, r := range s {
		n += max(1, utf16.RuneLen(r))
	}
	return n
}

// ---------------------------------------------------------------- scans

// coverage says what a scan could see. For saved worlds, chunks maps each stored chunk in range
// to its generation status. For exports, size is the stored X, Y, Z extent from the origin, or
// nil for a TSV listing, where every unlisted cell counts as air. extent is the X, Z range of
// the blocks found as minX, minZ, maxX, maxZ, or nil.
type coverage struct {
	world  bool
	chunks map[[2]int]string
	size   []int
	extent []int
}

// scan streams the non-air blocks inside an inclusive box, in the source's own coordinates, to
// s, which may be nil when only the coverage matters.
func scan(input string, box [6]int, worker Worker, s sink) (coverage, error) {
	if !needsWorker(input) {
		extent := []int{math.MaxInt, math.MaxInt, math.MinInt, math.MinInt}
		f := newFilter(
			[3]float64{float64(box[0]), float64(box[1]), float64(box[2])},
			[3]float64{float64(box[3]), float64(box[4]), float64(box[5])},
			func(x, y, z int, state string, light int) error {
				extent[0], extent[1] = min(extent[0], x), min(extent[1], z)
				extent[2], extent[3] = max(extent[2], x), max(extent[3], z)
				if s == nil {
					return nil
				}
				return s(x, y, z, state, light)
			})
		if err := f.tsv(input); err != nil {
			return coverage{}, err
		}
		c := coverage{chunks: map[[2]int]string{}}
		if extent[0] <= extent[2] {
			c.extent = extent
		}
		return c, nil
	}
	if worker == nil {
		return coverage{}, errors.New("reading " + input + " needs the Java save worker")
	}
	request := scanRequest{Op: "scan", Input: input, Box: box}
	if s != nil {
		file, err := os.CreateTemp("", "agent-minecraft-scan-*.tsv")
		if err != nil {
			return coverage{}, err
		}
		file.Close()
		defer os.Remove(file.Name())
		request.TSV = file.Name()
	}
	var result scanResult
	if err := worker(request, &result); err != nil {
		return coverage{}, err
	}
	c := coverage{world: result.World, chunks: map[[2]int]string{}, size: result.Size}
	if len(result.Extent) == 4 {
		c.extent = result.Extent
	}
	for key, status := range result.Chunks {
		var cx, cz int
		if _, err := fmt.Sscanf(key, "%d,%d", &cx, &cz); err != nil {
			return coverage{}, fmt.Errorf("save worker returned chunk %q", key)
		}
		c.chunks[[2]int{cx, cz}] = status
	}
	if s == nil {
		return c, nil
	}
	in, err := os.Open(request.TSV)
	if err != nil {
		return coverage{}, err
	}
	defer in.Close()
	err = eachLine(in, func(number int, line string) error {
		x, y, z, state, light, ok := parseRow(line)
		if !ok {
			return fmt.Errorf("save worker wrote an invalid block row %d", number)
		}
		return s(x, y, z, state, light)
	})
	return c, err
}
