package saves

import (
	"bytes"
	"encoding/json"
	"errors"
	"fmt"
	"image/png"
	"os"
	"os/exec"
	"path/filepath"
	"reflect"
	"strings"
	"testing"

	"github.com/n1ckoates/agent-minecraft/cli/internal/preview/world"
)

// fakeWorker answers each request with the JSON reply returns, after a round trip through JSON
// so that field names are checked as the Java worker would see them.
func fakeWorker(reply func(request map[string]any) (string, error)) Worker {
	return func(request, result any) error {
		data, err := json.Marshal(request)
		if err != nil {
			return err
		}
		var decoded map[string]any
		if err := json.Unmarshal(data, &decoded); err != nil {
			return err
		}
		text, err := reply(decoded)
		if err != nil {
			return err
		}
		return json.Unmarshal([]byte(text), result)
	}
}

// javaWorker runs the real SaveWorker when SAVES_JAVA_CLASSPATH holds the preview classes and the
// game libraries, as the parent CLI would.
func javaWorker(t *testing.T) Worker {
	t.Helper()
	classpath := os.Getenv("SAVES_JAVA_CLASSPATH")
	if classpath == "" {
		t.Skip("set SAVES_JAVA_CLASSPATH to test against the Java save worker")
	}
	return func(request, result any) error {
		data, err := json.Marshal(request)
		if err != nil {
			return err
		}
		cmd := exec.Command("java", "-cp", classpath, "com.nickoates.agentminecraft.preview.SaveWorker")
		cmd.Stdin = bytes.NewReader(data)
		var stdout, stderr bytes.Buffer
		cmd.Stdout, cmd.Stderr = &stdout, &stderr
		if err := cmd.Run(); err != nil {
			lines := strings.Split(strings.TrimSpace(stderr.String()), "\n")
			var message struct{ Error string }
			if json.Unmarshal([]byte(lines[len(lines)-1]), &message) == nil && message.Error != "" {
				return errors.New(message.Error)
			}
			return fmt.Errorf("%v: %s", err, stderr.String())
		}
		return json.Unmarshal(stdout.Bytes(), result)
	}
}

var testDefaults = map[string]string{
	"oak_stairs": "facing=north,half=bottom,shape=straight,waterlogged=false",
	"lantern":    "hanging=false,waterlogged=false",
}

// cubeBake gives every state a full block whose top face has its own flat colour.
func cubeBake(_ string, states []string) (*world.Baked, error) {
	baked := &world.Baked{States: map[string]world.State{}}
	top := world.Quad{
		P: world.V{Y: 1}, EU: world.V{X: 1}, EV: world.V{Z: 1}, N: world.V{Y: 1},
		UU: 1, VV: 1, Tint: world.V{X: 1, Y: 1, Z: 1}, Shade: 1, Cull: -1, AO: 1, Facing: 1,
	}
	for i, state := range states {
		baked.Textures = append(baked.Textures, world.Texture{W: 1, H: 1,
			RGBA: []byte{byte(60 + 40*i), byte(200 - 30*i), 90, 255}})
		q := top
		q.Tex = i
		baked.Models = append(baked.Models, []world.Quad{q})
		baked.States[state] = world.State{Opaque: 1, Block: 63, Parts: [][]world.Choice{{{Weight: 1, Model: i}}}}
	}
	return baked, nil
}

func TestReadTSVFiltersDistantBlocksAndProvidesMissingLight(t *testing.T) {
	dir := t.TempDir()
	file, out := filepath.Join(dir, "a.tsv"), filepath.Join(dir, "out")
	os.WriteFile(file, []byte("# comment\n0\t0\t0\tminecraft:oak_stairs\r\n90\t0\t0\tminecraft:stone\n0\t1\t0\tminecraft:air\n"), 0o644)
	view := world.View{Distance: 16}
	states, entityStates, entities, err := Read(file, out, view, nil)
	if err != nil {
		t.Fatal(err)
	}
	if !reflect.DeepEqual(states, []string{"minecraft:oak_stairs"}) || len(entityStates) != 0 || len(entities) != 0 {
		t.Fatalf("got %v %v %v", states, entityStates, entities)
	}
	if text, _ := os.ReadFile(out); string(text) != "0\t0\t0\tminecraft:oak_stairs\t0\n" {
		t.Fatalf("wrote %q", text)
	}
	for _, bad := range []string{"0\t0\t0\tminecraft:dirt\t16\n", "0\t0\tminecraft:dirt\n", "x\t0\t0\tminecraft:dirt\n"} {
		os.WriteFile(file, []byte("\n"+bad), 0o644)
		_, _, _, err := Read(file, out, view, nil)
		if err == nil || !strings.Contains(err.Error(), "a.tsv:2 expected tab-separated") {
			t.Fatalf("%q: %v", bad, err)
		}
	}
	os.WriteFile(file, []byte("0\t0\t0\tminecraft:a b\n"), 0o644)
	if _, _, _, err := Read(file, out, view, nil); err == nil || !strings.HasPrefix(err.Error(), "Invalid block state") {
		t.Fatal(err)
	}
}

func TestReadSendsTheCameraAndDecodesEntities(t *testing.T) {
	dir := t.TempDir()
	input := filepath.Join(dir, "room.nbt")
	os.WriteFile(input, nil, 0o644)
	var sent map[string]any
	worker := fakeWorker(func(request map[string]any) (string, error) {
		sent = request
		return `{"states":["minecraft:stone"],"entityStates":["minecraft:item_frame[map=false]"],
			"entities":[{"kind":"frame","x":1.5,"y":2,"z":3.5,"facing":1,"item":{"model":"demo:camera","flag":true},
			"rotation":3,"invisible":false,"glow":false}],"skipped":{"pig":2}}`, nil
	})
	view := world.View{X: 1.5, Y: 64.25, Z: -3, Yaw: 90, Distance: 48}
	states, entityStates, entities, err := Read(input, filepath.Join(dir, "out.tsv"), view, worker)
	if err != nil {
		t.Fatal(err)
	}
	want := map[string]any{"op": "read", "input": input, "tsv": filepath.Join(dir, "out.tsv"),
		"view": map[string]any{"x": 1.5, "y": 64.25, "z": -3.0, "distance": 48.0}}
	if !reflect.DeepEqual(sent, want) {
		t.Fatalf("sent %v", sent)
	}
	if len(states) != 1 || len(entityStates) != 1 || len(entities) != 1 {
		t.Fatalf("got %v %v %v", states, entityStates, entities)
	}
	if e := entities[0]; e.Kind != "frame" || e.Item == nil || e.Item.Model != "demo:camera" || !e.Item.Flag || e.Rotation != 3 || e.X != 1.5 {
		t.Fatalf("entity %+v", e)
	}
	if javaMap(map[string]int{"pig": 2, "armor_stand": 1}) != "{armor_stand=1, pig=2}" {
		t.Fatal("skipped entities print as Java maps")
	}
}

// cellWorker answers cell requests for one fully generated chunk (-1, 0) whose only section is
// Y 0.
func cellWorker() Worker {
	return fakeWorker(func(r map[string]any) (string, error) {
		x, y, z := int(r["x"].(float64)), int(r["y"].(float64)), int(r["z"].(float64))
		if r["op"] != "cell" {
			return "", errors.New("unexpected op")
		}
		if x>>4 != -1 || z>>4 != 0 {
			return `{"chunk":null}`, nil
		}
		if y>>4 != 0 {
			return `{"chunk":{"status":"minecraft:full","sections":[0]}}`, nil
		}
		switch {
		case x == -13 && y == 0 && z == 5:
			return `{"chunk":{"status":"minecraft:full","sections":[0],"stored":"minecraft:stone",
				"blockLight":0,"skyLight":null,"biome":"minecraft:desert","blockEntities":[]}}`, nil
		case x == -13 && y == 1 && z == 5:
			return `{"chunk":{"status":"minecraft:full","sections":[0],"stored":"minecraft:oak_stairs[facing=east]",
				"blockLight":7,"skyLight":null,"biome":"minecraft:desert",
				"blockEntities":[{"id":"minecraft:sign","snbt":"{id:\"minecraft:sign\"}"}]}}`, nil
		}
		return `{"chunk":{"status":"minecraft:full","sections":[0],"stored":"minecraft:air",
			"blockLight":null,"skyLight":null,"biome":"minecraft:desert","blockEntities":[]}}`, nil
	})
}

// world writes region r.-1.0 holding chunk (-1, 0) only: section 0 is air with stone at
// -13, 0, 5, east-facing oak stairs above it with block light 7, and a sign block entity there.
func testWorld(t *testing.T) string {
	t.Helper()
	dir := t.TempDir()
	regions := filepath.Join(dir, "world/dimensions/minecraft/overworld/region")
	os.MkdirAll(regions, 0o755)
	words := make([]int64, 256)
	i := 5<<4 | 3
	above := 1<<8 | i
	words[i/16] |= 1 << (i % 16 * 4)
	words[above/16] |= 2 << (above % 16 * 4)
	light := make([]byte, 2048)
	if above&1 == 0 {
		light[above>>1] = 0x07
	} else {
		light[above>>1] = 0x70
	}
	chunk := compound{
		{"sections", list{10, []any{
			compound{{"Y", int8(-1)}},
			compound{
				{"block_states", compound{
					{"palette", list{10, []any{
						compound{{"Name", "minecraft:air"}},
						compound{{"Name", "minecraft:stone"}},
						compound{{"Name", "minecraft:oak_stairs"}, {"Properties", compound{{"facing", "east"}}}},
					}}},
					{"data", words},
				}},
				{"Y", int8(0)},
				{"biomes", compound{{"palette", list{8, []any{"minecraft:desert"}}}}},
				{"BlockLight", light},
			},
		}}},
		{"status", "minecraft:full"},
		{"block_entities", list{10, []any{compound{
			{"id", "minecraft:sign"}, {"x", int32(-13)}, {"y", int32(1)}, {"z", int32(5)},
		}}}},
	}
	writeRegion(t, filepath.Join(regions, "r.-1.0.mca"), map[int]compound{31: chunk})
	return filepath.Join(dir, "world")
}

func inspectWorlds(t *testing.T, run func(t *testing.T, world string, worker Worker)) {
	t.Run("fake", func(t *testing.T) { run(t, testWorld(t), cellWorker()) })
	t.Run("java", func(t *testing.T) { run(t, testWorld(t), javaWorker(t)) })
}

func TestInspectReportsExactStatesAndDefaultedProperties(t *testing.T) {
	inspectWorlds(t, func(t *testing.T, world string, worker Worker) {
		stone, err := Inspect([]string{"inspect", world, "-13", "0", "5"}, worker, testDefaults)
		if err != nil {
			t.Fatal(err)
		}
		if stone["status"] != "block" || stone["state"] != "minecraft:stone" || stone["biome"] != "minecraft:desert" {
			t.Fatalf("stone %v", stone)
		}
		if stone["chunk"].(map[string]any)["status"] != "minecraft:full" {
			t.Fatalf("chunk %v", stone["chunk"])
		}
		stairs, err := Inspect([]string{"inspect", world, "-13", "1", "5"}, worker, testDefaults)
		if err != nil {
			t.Fatal(err)
		}
		if stairs["state"] != "minecraft:oak_stairs[facing=east,half=bottom,shape=straight,waterlogged=false]" ||
			stairs["stored"] != "minecraft:oak_stairs[facing=east]" ||
			!reflect.DeepEqual(stairs["defaulted"], []string{"half", "shape", "waterlogged"}) {
			t.Fatalf("stairs %v", stairs)
		}
		light := stairs["light"].(map[string]any)
		if light["block"] != 7 || light["sky"] != nil {
			t.Fatalf("light %v", light)
		}
		if stairs["blockEntity"].(map[string]any)["id"] != "minecraft:sign" {
			t.Fatalf("block entity %v", stairs["blockEntity"])
		}
		data, _ := json.Marshal(stairs)
		if !strings.Contains(string(data), `"light":{"block":7,"sky":null}`) {
			t.Fatalf("json %s", data)
		}
	})
}

func TestInspectDistinguishesAirFromAbsentData(t *testing.T) {
	inspectWorlds(t, func(t *testing.T, world string, worker Worker) {
		inspect := func(input string, x, y, z int) map[string]any {
			t.Helper()
			r, err := Inspect([]string{"inspect", input, fmt.Sprint(x), fmt.Sprint(y), fmt.Sprint(z)}, worker, testDefaults)
			if err != nil {
				t.Fatal(err)
			}
			return r
		}
		if air := inspect(world, -12, 0, 5); air["status"] != "air" || air["state"] != "minecraft:air" {
			t.Fatalf("air %v", air)
		}
		unsaved := inspect(world, -17, 0, 5)
		if unsaved["status"] != "absent" || unsaved["state"] != nil || !strings.Contains(unsaved["reason"].(string), "chunk -2,0 is not saved") {
			t.Fatalf("unsaved %v", unsaved)
		}
		if r := inspect(world, 3, 0, 5); !strings.Contains(r["reason"].(string), "r.0.0.mca") {
			t.Fatalf("no region %v", r)
		}
		if r := inspect(world, -13, 40, 5); r["status"] != "absent" || !strings.Contains(r["reason"].(string), "0 to 15") {
			t.Fatalf("too high %v", r)
		}
		// A single region file input is read in place, without writing to it.
		file := filepath.Join(world, "dimensions/minecraft/overworld/region/r.-1.0.mca")
		before, _ := os.ReadFile(file)
		if r := inspect(file, -13, 0, 5); r["status"] != "block" {
			t.Fatalf("region file %v", r)
		}
		if r := inspect(file, 3, 0, 5); !strings.Contains(r["reason"].(string), "region file r.0.0.mca") {
			t.Fatalf("other region %v", r)
		}
		if after, _ := os.ReadFile(file); !bytes.Equal(before, after) {
			t.Fatal("inspect changed the region file")
		}
	})
}

func TestInspectWarnsAboutPartialChunks(t *testing.T) {
	world := testWorld(t)
	worker := fakeWorker(func(map[string]any) (string, error) {
		return `{"chunk":{"status":"minecraft:features","sections":[]}}`, nil
	})
	r, err := Inspect([]string{"inspect", world, "-13", "0", "5"}, worker, nil)
	if err != nil {
		t.Fatal(err)
	}
	if r["reason"] != "chunk has no block sections" || !strings.Contains(r["warning"].(string), "not fully generated") {
		t.Fatalf("%v", r)
	}
}

func TestInspectExportsUseLocalBounds(t *testing.T) {
	dir := t.TempDir()
	tsv := filepath.Join(dir, "a.tsv")
	os.WriteFile(tsv, []byte("1\t2\t3\tminecraft:lantern\t15\n"), 0o644)
	r, err := Inspect([]string{"inspect", tsv, "1", "2", "3"}, nil, testDefaults)
	if err != nil || r["state"] != "minecraft:lantern[hanging=false,waterlogged=false]" {
		t.Fatalf("%v %v", r, err)
	}
	r, err = Inspect([]string{"inspect", tsv, "0", "0", "0"}, nil, testDefaults)
	if err != nil || r["status"] != "air" || r["note"] == nil {
		t.Fatalf("%v %v", r, err)
	}

	nbt := filepath.Join(dir, "a.nbt")
	writeGzipNBT(t, nbt, compound{
		{"size", list{3, []any{int32(2), int32(1), int32(1)}}},
		{"palette", list{10, []any{compound{{"Name", "minecraft:stone"}}}}},
		{"blocks", list{10, []any{compound{{"state", int32(0)}, {"pos", list{3, []any{int32(0), int32(0), int32(0)}}}}}}},
	})
	exportWorker := fakeWorker(func(r map[string]any) (string, error) {
		box := r["box"].([]any)
		if path, _ := r["tsv"].(string); path != "" && box[0].(float64) == 0 {
			os.WriteFile(path, []byte("0\t0\t0\tminecraft:stone\t0\n"), 0o644)
		}
		return `{"world":false,"chunks":{},"size":[2,1,1]}`, nil
	})
	for name, worker := range map[string]func(*testing.T) Worker{
		"fake": func(*testing.T) Worker { return exportWorker },
		"java": javaWorker,
	} {
		t.Run(name, func(t *testing.T) {
			worker := worker(t)
			check := func(x int, status, state string) {
				t.Helper()
				r, err := Inspect([]string{"inspect", nbt, fmt.Sprint(x), "0", "0"}, worker, testDefaults)
				if err != nil || r["status"] != status || state != "" && r["state"] != state {
					t.Fatalf("x %d: %v %v", x, r, err)
				}
			}
			check(0, "block", "minecraft:stone")
			check(1, "air", "minecraft:structure_void")
			check(2, "absent", "")
		})
	}
}

func TestSliceDrawsCutBlocksFloorsVoidAndAbsentChunks(t *testing.T) {
	scanWorker := fakeWorker(func(r map[string]any) (string, error) {
		if path, _ := r["tsv"].(string); path != "" {
			os.WriteFile(path, []byte("-13\t0\t5\tminecraft:stone\t0\n-13\t1\t5\tminecraft:oak_stairs[facing=east]\t7\n"), 0o644)
		}
		return `{"world":true,"chunks":{"-1,0":"minecraft:full"},"extent":[-13,5,-13,5]}`, nil
	})
	for name, worker := range map[string]func(*testing.T) Worker{
		"fake": func(*testing.T) Worker { return scanWorker },
		"java": javaWorker,
	} {
		t.Run(name, func(t *testing.T) {
			worker := worker(t)
			world := testWorld(t)
			out := filepath.Join(t.TempDir(), "plan.png")
			result, err := slice([]string{"slice", world, "--y", "1", "--from", "-20,0", "--to", "-11,9",
				"--scale", "8", "--out", out}, worker, cubeBake)
			if err != nil {
				t.Fatal(err)
			}
			if result["output"] != out || result["bounds"].(map[string]any)["from"] != "-20,0" {
				t.Fatalf("%v", result)
			}
			columns := result["columns"].(map[string]any)
			// The stairs are cut; x -20..-17 is chunk -2, which is not saved.
			if columns["cut"] != 1 || columns["absent"] != 40 || columns["empty"] != 59 || result["absentChunks"] != 1 {
				t.Fatalf("columns %v, result %v", columns, result)
			}
			if result["coordinates"] != "absolute" || result["states"] != 2 {
				t.Fatalf("%v", result)
			}
			file, _ := os.Open(out)
			defer file.Close()
			img, err := png.Decode(file)
			if err != nil {
				t.Fatal(err)
			}
			if img.Bounds().Dx() != result["width"] || img.Bounds().Dy() != result["height"] {
				t.Fatalf("image %v, result %v", img.Bounds(), result)
			}
			at := func(x, y int) int {
				r, g, b, _ := img.At(x, y).RGBA()
				return int(r>>8)<<16 | int(g>>8)<<8 | int(b>>8)
			}
			absent := at(marginLeft+4, marginTop+4)
			empty := at(marginLeft+8*8+4, marginTop+1*8+4)
			stairs := at(marginLeft+7*8+4, marginTop+5*8+4)
			if empty != colorVoid || absent != hatchA && absent != hatchB || stairs == empty || stairs == absent {
				t.Fatalf("absent %06x empty %06x stairs %06x", absent, empty, stairs)
			}
			// The stone below the stairs is hidden; the cut outline darkens the stairs' edge.
			if edge := at(marginLeft+7*8, marginTop+5*8+4); edge == stairs {
				t.Fatal("the cut block has no outline")
			}
		})
	}
}

func TestSliceFindsBoundsAutomaticallyAndShowsLowerFloors(t *testing.T) {
	dir := t.TempDir()
	tsv, out := filepath.Join(dir, "room.tsv"), filepath.Join(dir, "room.png")
	var rows strings.Builder
	for x := 0; x < 5; x++ {
		for z := 0; z < 5; z++ {
			fmt.Fprintf(&rows, "%d\t0\t%d\tminecraft:oak_planks\n", x, z)
			if x == 0 || z == 0 || x == 4 || z == 4 {
				fmt.Fprintf(&rows, "%d\t1\t%d\tminecraft:stone_bricks\n", x, z)
			}
		}
	}
	os.WriteFile(tsv, []byte(rows.String()), 0o644)
	result, err := slice([]string{"slice", tsv, "--y", "1", "--out", out}, nil, cubeBake)
	if err != nil {
		t.Fatal(err)
	}
	bounds := result["bounds"].(map[string]any)
	if bounds["from"] != "-1,-1" || bounds["to"] != "5,5" {
		t.Fatalf("bounds %v", bounds)
	}
	columns := result["columns"].(map[string]any)
	if columns["cut"] != 16 || columns["below"] != 9 || result["coordinates"] != "export-local" {
		t.Fatalf("%v", result)
	}
	if _, ok := result["absentChunks"]; ok {
		t.Fatal("exports have no chunks")
	}
	if result["scale"] != 16 {
		t.Fatalf("scale %v", result["scale"])
	}
	layer, _ := json.Marshal(result["layer"])
	if string(layer) != `{"minecraft:stone_bricks":16}` {
		t.Fatalf("layer %s", layer)
	}
	if _, err := slice([]string{"slice", tsv, "--y", "9", "--out", out}, nil, cubeBake); err == nil ||
		!strings.Contains(err.Error(), "No blocks at Y=9") {
		t.Fatal(err)
	}
}

func TestArgumentsAreChecked(t *testing.T) {
	dir := t.TempDir()
	for _, args := range [][]string{
		{"inspect", dir, "1", "2"},
		{"inspect", dir, "1", "2", "x"},
		{"inspect", dir, "1", "2", "3", "--bogus", "1"},
		{"slice", dir, "--y", "1"},
		{"slice", dir, "--y", "1", "--out", "a.png", "--from", "1,2"},
		{"slice", dir, "--y", "1", "--out", "a.png", "--depth", "99"},
		{"slice", dir, "--y", "1", "--out", "a.png", "--bogus", "1"},
		{"slice", dir, "--y", "1", "--out", "a.png", "--y", "2"},
		{"slice", dir, "--y", "1", "--out", "a.jpg"},
		{"slice", dir, "--y", "1", "--out", "a.png", "--center", "1,2"},
		{"slice", dir, "--y", "1", "--out", "a.png", "--from", "0,0", "--to", "3000,0"},
		{"slice", dir, "--y"},
		{"slice", filepath.Join(dir, "missing"), "--y", "1", "--out", "a.png"},
		{"bogus"},
		{},
	} {
		var err error
		if len(args) > 0 && args[0] == "slice" {
			_, err = slice(args, nil, cubeBake)
		} else {
			_, err = Inspect(args, nil, nil)
		}
		if err == nil {
			t.Errorf("%q was accepted", args)
		}
	}
	if _, err := Slice([]string{"inspect"}, nil, "", nil); err == nil || err.Error() != Help {
		t.Errorf("slice with another command: %v", err)
	}
}

func TestValuesFollowJava(t *testing.T) {
	if ceilDiv(-20, 8) != -2 || ceilDiv(-16, 8) != -2 || ceilDiv(9, 8) != 2 || ceilDiv(0, 8) != 0 {
		t.Error("ceilDiv")
	}
	if round(.5) != 1 || round(-.5) != 0 || round(2.4999) != 2 {
		t.Error("round")
	}
	if mix(0xffffff, 0, .5) != 0x808080 {
		t.Errorf("mix %06x", mix(0xffffff, 0, .5))
	}
	if javaLength("a\U0001F600") != 3 || !javaSpace(' ') || javaSpace(' ') {
		t.Error("Java strings")
	}
	data, _ := json.Marshal(Counts{{"b", 3}, {"a", 1}})
	if string(data) != `{"b":3,"a":1}` {
		t.Errorf("counts %s", data)
	}
}

func TestReadEntitiesFromTheJavaWorker(t *testing.T) {
	worker := javaWorker(t)
	dir := t.TempDir()
	input, tsv := filepath.Join(dir, "room.nbt"), filepath.Join(dir, "room.tsv")
	writeGzipNBT(t, input, compound{
		{"size", list{3, []any{int32(1), int32(1), int32(1)}}},
		{"palette", list{10, []any{compound{{"Name", "minecraft:stone"}}}}},
		{"blocks", list{10, []any{compound{{"state", int32(0)}, {"pos", list{3, []any{int32(0), int32(0), int32(0)}}}}}}},
		{"entities", list{10, []any{
			compound{{"pos", list{6, []any{.5, 1.0, .5}}}, {"nbt", compound{
				{"id", "minecraft:block_display"},
				{"block_state", compound{{"Name", "minecraft:oak_stairs"}, {"Properties", compound{{"half", "top"}}}}},
				{"brightness", compound{{"block", int32(12)}, {"sky", int32(3)}}},
			}}},
			compound{{"pos", list{6, []any{.5, 1.0, .5}}}, {"nbt", compound{
				{"id", "minecraft:glow_item_frame"}, {"Facing", int8(1)},
				{"Item", compound{{"id", "minecraft:filled_map"}, {"count", int32(1)}}},
			}}},
			compound{{"pos", list{6, []any{.5, 1.0, .5}}}, {"nbt", compound{{"id", "minecraft:painting"}, {"variant", "minecraft:sunset"}}}},
			compound{{"pos", list{6, []any{.5, 1.0, .5}}}, {"nbt", compound{{"id", "minecraft:pig"}}}},
		}}},
	})
	states, entityStates, entities, err := Read(input, tsv, world.View{X: .5, Y: 2, Z: -3, Distance: 16}, worker)
	if err != nil {
		t.Fatal(err)
	}
	if !reflect.DeepEqual(states, []string{"minecraft:stone"}) ||
		!reflect.DeepEqual(entityStates, []string{"minecraft:glow_item_frame[map=true]", "minecraft:oak_stairs[half=top]"}) {
		t.Fatalf("states %v, entity states %v", states, entityStates)
	}
	if len(entities) != 3 {
		t.Fatalf("entities %+v", entities)
	}
	display, frame, painting := entities[0], entities[1], entities[2]
	if display.Kind != "display" || display.BlockState != "minecraft:oak_stairs[half=top]" || display.Light != 12|3<<4 ||
		len(display.Transformation) != 16 || display.Transformation[0] != 1 || display.Billboard != "fixed" || display.X != .5 {
		t.Fatalf("display %+v", display)
	}
	if frame.Kind != "frame" || !frame.Glow || frame.Facing != 1 || frame.Item == nil || frame.Item.Model != "minecraft:filled_map" {
		t.Fatalf("frame %+v", frame)
	}
	if painting.Kind != "painting" || painting.Variant != "minecraft:sunset" || painting.Facing != 3 {
		t.Fatalf("painting %+v", painting)
	}
}
