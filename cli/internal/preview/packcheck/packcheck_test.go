package packcheck

import (
	"archive/zip"
	"bytes"
	"image"
	"image/png"
	"os"
	"path/filepath"
	"reflect"
	"slices"
	"strings"
	"testing"
)

// fixture is a made-up client JAR and pack folder; no game files needed.
type fixture struct {
	t       *testing.T
	dir     string
	vanilla map[string][]byte
}

func newFixture(t *testing.T) *fixture {
	f := &fixture{t: t, dir: t.TempDir(), vanilla: map[string][]byte{}}
	f.put("vanilla", "minecraft/models/item/generated.json", "{'parent':'builtin/generated'}")
	f.put("vanilla", "minecraft/models/block/cube_all.json",
		"{'textures':{'particle':'#all'},'elements':[{'from':[0,0,0],'to':[16,16,16],'faces':{'up':{'texture':'#all'}}}]}")
	f.put("vanilla", "minecraft/models/block/stone.json", "{'parent':'block/cube_all','textures':{'all':'block/stone'}}")
	f.put("vanilla", "minecraft/items/stone.json", "{'model':{'type':'model','model':'block/stone'}}")
	f.png("vanilla", "minecraft/textures/block/stone.png", 16, 16)
	f.png("pack", "t/textures/item/sheet.png", 16, 16)
	return f
}

func (f *fixture) raw(layer, path string, data []byte) {
	if layer == "vanilla" {
		f.vanilla["assets/"+path] = data
		return
	}
	file := filepath.Join(f.dir, layer, "assets", filepath.FromSlash(path))
	if err := os.MkdirAll(filepath.Dir(file), 0o755); err != nil {
		f.t.Fatal(err)
	}
	if err := os.WriteFile(file, data, 0o644); err != nil {
		f.t.Fatal(err)
	}
}

func (f *fixture) put(layer, path, text string) {
	f.raw(layer, path, []byte(strings.ReplaceAll(text, "'", `"`)))
}

func (f *fixture) png(layer, path string, w, h int) {
	var b bytes.Buffer
	if err := png.Encode(&b, image.NewNRGBA(image.Rect(0, 0, w, h))); err != nil {
		f.t.Fatal(err)
	}
	f.raw(layer, path, b.Bytes())
}

func writeZip(t *testing.T, file string, entries map[string][]byte) {
	t.Helper()
	out, err := os.Create(file)
	if err != nil {
		t.Fatal(err)
	}
	z := zip.NewWriter(out)
	names := make([]string, 0, len(entries))
	for name := range entries {
		names = append(names, name)
	}
	slices.Sort(names)
	for _, name := range names {
		w, err := z.Create(name)
		if err != nil {
			t.Fatal(err)
		}
		w.Write(entries[name])
	}
	if err := z.Close(); err != nil {
		t.Fatal(err)
	}
	out.Close()
}

func (f *fixture) jar() string {
	file := filepath.Join(f.dir, "client.jar")
	writeZip(f.t, file, f.vanilla)
	return file
}

func (f *fixture) packDir() string {
	dir := filepath.Join(f.dir, "pack")
	if err := os.MkdirAll(filepath.Join(dir, "assets"), 0o755); err != nil {
		f.t.Fatal(err)
	}
	return dir
}

func (f *fixture) check(events ...string) Report {
	f.t.Helper()
	r, err := Check(f.jar(), f.packDir(), events)
	if err != nil {
		f.t.Fatal(err)
	}
	return r
}

func has(t *testing.T, messages []string, parts ...string) {
	t.Helper()
	for _, m := range messages {
		all := true
		for _, p := range parts {
			all = all && strings.Contains(m, p)
		}
		if all {
			return
		}
	}
	t.Errorf("no message with %q in %q", parts, messages)
}

func none(t *testing.T, messages []string, part string) {
	t.Helper()
	for _, m := range messages {
		if strings.Contains(m, part) {
			t.Errorf("unexpected %q in %q", part, messages)
		}
	}
}

func empty(t *testing.T, what string, messages []string) {
	t.Helper()
	if len(messages) != 0 {
		t.Errorf("%s: %q", what, messages)
	}
}

const cube = "'elements':[{'from':[0,0,0],'to':[16,16,16],'faces':{'north':{'texture':'#sheet'},'south':{'texture':'sheet'}}}]"

func TestCleanPackPasses(t *testing.T) {
	f := newFixture(t)
	f.put("pack", "t/items/mask.json", "{'model':{'type':'minecraft:model','model':'t:item/mask'}}")
	f.put("pack", "t/models/item/mask.json", "{'textures':{'sheet':'t:item/sheet','particle':'#sheet'},"+cube+"}")
	f.put("pack", "t/items/flat.json", "{'model':{'type':'model','model':'t:item/flat'}}")
	f.put("pack", "t/models/item/flat.json", "{'parent':'item/generated','textures':{'layer0':'t:item/sheet'}}")
	r := f.check()
	empty(t, "failures", r.Failures)
	empty(t, "warnings", r.Warnings)
	if want := map[string]int{"items": 2, "models": 2}; !reflect.DeepEqual(r.Counts, want) {
		t.Errorf("counts %v, want %v", r.Counts, want)
	}
}

func TestUndefinedFaceAliasInUsedModelFails(t *testing.T) {
	f := newFixture(t)
	f.put("pack", "t/items/mask.json", "{'model':{'type':'model','model':'t:item/mask'}}")
	f.put("pack", "t/models/item/mask.json",
		"{'textures':{'sheet':'t:item/sheet'},'elements':[{'from':[0,0,0],'to':[16,16,16],'faces':"+
			"{'north':{'texture':'#sheet'},'south':{'texture':'#missing_sheet'}}}]}")
	r := f.check()
	if want := []string{"models/t:item/mask -> south face texture #missing_sheet is not defined (checkerboard), used by items/t:mask"}; !reflect.DeepEqual(r.Failures, want) {
		t.Errorf("failures %q, want %q", r.Failures, want)
	}
}

func TestTemplatesWithOpenSlotsPass(t *testing.T) {
	// An abstract parent leaves #sheet to its children; one child fills it, one is unused.
	f := newFixture(t)
	f.put("pack", "t/models/item/template.json", "{"+cube+"}")
	f.put("pack", "t/models/item/red.json", "{'parent':'t:item/template','textures':{'sheet':'t:item/sheet'}}")
	f.put("pack", "t/items/red.json", "{'model':{'type':'model','model':'t:item/red'}}")
	r := f.check()
	empty(t, "failures", r.Failures)
	empty(t, "warnings", r.Warnings)
}

func TestUnusedLeafWithOpenSlotOnlyWarns(t *testing.T) {
	f := newFixture(t)
	f.put("pack", "t/models/item/loose.json", "{"+cube+"}")
	r := f.check()
	empty(t, "failures", r.Failures)
	if want := []string{"models/t:item/loose (unused by any item or blockstate) -> north face texture #sheet is not defined (checkerboard)"}; !reflect.DeepEqual(r.Warnings, want) {
		t.Errorf("warnings %q, want %q", r.Warnings, want)
	}
}

func TestInheritedChildMissingSlotFails(t *testing.T) {
	f := newFixture(t)
	f.put("pack", "t/models/item/template.json", "{"+cube+"}")
	f.put("pack", "t/models/item/blue.json", "{'parent':'t:item/template','textures':{'shee':'t:item/sheet'}}")
	f.put("pack", "t/items/blue.json", "{'model':{'type':'model','model':'t:item/blue'}}")
	r := f.check()
	has(t, r.Failures, "t:item/blue", "#sheet", "not defined")
	none(t, r.Failures, "template")
}

func TestAliasChainsAndCyclesResolve(t *testing.T) {
	f := newFixture(t)
	f.put("pack", "t/items/a.json", "{'model':{'type':'model','model':'t:item/a'}}")
	f.put("pack", "t/models/item/a.json", "{'textures':{'sheet':'#mid','mid':'#base','base':'t:item/sheet'},"+cube+"}")
	f.put("pack", "t/items/b.json", "{'model':{'type':'model','model':'t:item/b'}}")
	f.put("pack", "t/models/item/b.json", "{'textures':{'sheet':'#mid','mid':'#sheet'},"+cube+"}")
	f.put("pack", "t/items/c.json", "{'model':{'type':'model','model':'t:item/c'}}")
	f.put("pack", "t/models/item/c.json", "{'textures':{'sheet':{'sprite':'t:item/nope'}},"+cube+"}")
	r := f.check()
	none(t, r.Failures, "t:item/a ")
	has(t, r.Failures, "models/t:item/b -> north face texture #sheet is an alias cycle #sheet -> #mid -> #sheet")
	has(t, r.Failures, "models/t:item/c -> missing texture t:item/nope")
	has(t, r.Failures, "models/t:item/c -> north face texture #sheet names missing texture t:item/nope")
}

func TestParentsMustExistAndNotLoop(t *testing.T) {
	f := newFixture(t)
	f.put("pack", "t/models/item/orphan.json", "{'parent':'t:item/gone'}")
	f.put("pack", "t/models/item/x.json", "{'parent':'t:item/y'}")
	f.put("pack", "t/models/item/y.json", "{'parent':'t:item/x'}")
	f.put("pack", "t/models/item/bad.json", "{'parent':{}}")
	f.put("pack", "t/models/item/num.json", "{'parent':5}")
	r := f.check()
	has(t, r.Failures, "models/t:item/orphan -> missing parent t:item/gone")
	has(t, r.Failures, "parent cycle t:item/x -> t:item/y -> t:item/x")
	has(t, r.Failures, "models/t:item/bad: invalid parent {}")
	// A number names minecraft:5, as Gson reads any primitive as a string.
	has(t, r.Failures, "models/t:item/num -> missing parent minecraft:5")
	cycles := 0
	for _, m := range r.Failures {
		if strings.Contains(m, "cycle") {
			cycles++
		}
	}
	if cycles != 1 {
		t.Errorf("%d cycle failures in %q", cycles, r.Failures)
	}
}

func TestBrokenAncestor(t *testing.T) {
	f := newFixture(t)
	f.put("pack", "t/models/item/base.json", "[]")
	f.put("pack", "t/models/item/child.json", "{'parent':'t:item/base'}")
	r := f.check()
	has(t, r.Failures, "models/t:item/base: not an object")
	// Each chain problem is reported once, from the first model it reaches.
	has(t, r.Failures, "models/t:item/base -> invalid ancestor t:item/base")
	none(t, r.Failures, "models/t:item/child")
}

func TestGeneratedLayersResolve(t *testing.T) {
	f := newFixture(t)
	f.put("pack", "t/items/flat.json", "{'model':{'type':'model','model':'t:item/flat'}}")
	f.put("pack", "t/models/item/flat.json", "{'parent':'item/generated','textures':{'layer0':'#paint'}}")
	r := f.check()
	has(t, r.Failures, "models/t:item/flat -> generated layer texture #layer0 leads to undefined #paint (checkerboard), used by items/t:flat")
}

func TestReplacedVanillaModelIsReachedThroughVanillaItem(t *testing.T) {
	f := newFixture(t)
	f.put("pack", "minecraft/models/block/stone.json", "{'parent':'block/cube_all','textures':{'al':'block/stone'}}")
	r := f.check()
	has(t, r.Failures, "minecraft:block/stone", "#all", "items/minecraft:stone")
}

func TestReplacedVanillaTemplateIsNotAnOrphan(t *testing.T) {
	f := newFixture(t)
	f.put("pack", "minecraft/models/block/cube_all.json",
		"{'elements':[{'from':[0,0,0],'to':[16,16,16],'faces':{'up':{'texture':'#all'}}}]}")
	r := f.check()
	empty(t, "failures", r.Failures)
	empty(t, "warnings", r.Warnings)
}

func TestItemAndSpecialReferences(t *testing.T) {
	f := newFixture(t)
	f.put("pack", "t/items/chest.json",
		"{'model':{'type':'special','base':'t:item/base','model':{'type':'chest','texture':'normal'}}}")
	f.put("pack", "t/items/pick.json",
		"{'model':{'type':'select','property':'display_context','cases':[{'when':'gui','model':{'type':'model','model':'t:item/gone'}}],"+
			"'fallback':{'type':'model','model':'block/stone'}}}")
	f.put("pack", "t/items/bad.json", "{'model':{'type':'model','model':'T:Bad'}}")
	f.put("pack", "t/items/broken.json", "{'model':")
	r := f.check()
	has(t, r.Failures, "items/t:chest -> missing model t:item/base")
	has(t, r.Failures, "items/t:pick -> missing model t:item/gone")
	has(t, r.Failures, "items/t:bad -> invalid model id 'T:Bad'")
	has(t, r.Failures, "items/t:broken: ")
	none(t, r.Failures, "chest -> missing model t:normal")
}

func TestBlockstates(t *testing.T) {
	f := newFixture(t)
	f.put("pack", "t/blockstates/good.json",
		"{'variants':{'':[{'model':'block/stone'},{'model':'block/stone','y':90}]}}")
	f.put("pack", "t/blockstates/gone.json", "{'multipart':[{'apply':{'model':'t:block/gone'}}]}")
	f.put("pack", "t/blockstates/shape.json", "{'variants':{'':{'modle':'block/stone'}}}")
	f.put("pack", "t/blockstates/empty.json", "{}")
	f.put("pack", "t/blockstates/none.json", "{'variants':{'':[]}}")
	f.put("pack", "t/blockstates/apply.json", "{'multipart':[{'when':{}}]}")
	r := f.check()
	has(t, r.Failures, "blockstates/t:gone -> missing model t:block/gone")
	has(t, r.Failures, "blockstates/t:shape: variant '' needs a 'model' string")
	has(t, r.Failures, "blockstates/t:empty: needs 'variants' or 'multipart'")
	has(t, r.Failures, "blockstates/t:none: variant '' has no models")
	has(t, r.Failures, "blockstates/t:apply: multipart entry 0 needs 'apply'")
	none(t, r.Failures, "t:good")
	if r.Counts["blockstates"] != 2 {
		t.Errorf("counts %v", r.Counts)
	}
}

func TestSounds(t *testing.T) {
	f := newFixture(t)
	f.raw("pack", "t/sounds/a.ogg", []byte{1})
	f.put("pack", "t/sounds.json",
		"{'ok':{'sounds':['t:a',{'name':'t:a','volume':0.5,'preload':true},{'name':'t:ok','type':'event'},"+
			"{'name':'minecraft:ambient/cave/cave1'},{'name':'minecraft:block.stone.break','type':'event'}]},"+
			"'gone':{'sounds':['t:missing']},"+
			"'badtype':{'sounds':[{'name':'t:a','type':'sound'}]},"+
			"'noname':{'sounds':[{'volume':1}]},"+
			"'event':{'sounds':[{'name':'t:nope','type':'event'}]},"+
			"'shape':{'sounds':'t:a','replace':'yes'},"+
			"'fields':{'subtitle':1,'sounds':[{'name':'t:a','stream':1,'weight':1.5},7]}}")
	r := f.check()
	has(t, r.Failures, "t:sounds.json gone -> missing sound file t:sounds/missing.ogg")
	has(t, r.Failures, `t:sounds.json badtype: t:a has type "sound"; use "file" or "event"`)
	has(t, r.Failures, "t:sounds.json noname: sound entry needs a 'name' string")
	has(t, r.Failures, "t:sounds.json event -> missing sound event t:nope")
	has(t, r.Failures, "t:sounds.json shape: 'sounds' must be a list")
	has(t, r.Failures, "t:sounds.json shape: 'replace' must be true or false")
	has(t, r.Failures, "t:sounds.json fields: 'subtitle' must be a string")
	has(t, r.Failures, "t:sounds.json fields: t:a 'stream' must be true or false")
	has(t, r.Failures, "t:sounds.json fields: t:a 'weight' must be an integer")
	has(t, r.Failures, "t:sounds.json fields: sound entry must be a name or an object")
	none(t, r.Failures, " ok")
	if want := []string{"not verified, as built-in sounds are not in the client JAR: event minecraft:block.stone.break, minecraft:ambient/cave/cave1"}; !reflect.DeepEqual(r.Warnings, want) {
		t.Errorf("warnings %q, want %q", r.Warnings, want)
	}
	if r.Counts["sound_events"] != 7 {
		t.Errorf("counts %v", r.Counts)
	}
	// Known registry events verify, while built-in sound files still cannot.
	r = f.check("minecraft:block.stone.break", "minecraft:other")
	if want := []string{"not verified, as built-in sounds are not in the client JAR: minecraft:ambient/cave/cave1"}; !reflect.DeepEqual(r.Warnings, want) {
		t.Errorf("warnings %q, want %q", r.Warnings, want)
	}
}

func TestInvalidSoundsJSON(t *testing.T) {
	f := newFixture(t)
	f.put("pack", "t/sounds.json", "{'a':")
	f.put("pack", "u/sounds.json", "[]")
	r := f.check()
	has(t, r.Failures, "t:sounds.json: ")
	has(t, r.Failures, "u:sounds.json: not an object")
}

func TestLenientJSONFails(t *testing.T) {
	// The client parses resources strictly.
	f := newFixture(t)
	f.raw("pack", "t/items/a.json", []byte(`{"model": {"type": "model", "model": "block/stone"}} // note`))
	f.raw("pack", "t/items/b.json", []byte(`{model: {"type": "model", "model": "block/stone"}}`))
	f.raw("pack", "t/items/c.json", []byte(`{"model": {"type": "model", "model": "block/stone"},}`))
	f.raw("pack", "t/items/d.json", nil)
	r := f.check()
	for _, name := range []string{"a", "b", "c", "d"} {
		has(t, r.Failures, "items/t:"+name+": ")
	}
}

func TestAnimationMetadata(t *testing.T) {
	f := newFixture(t)
	f.png("pack", "t/textures/a.png", 16, 64)
	f.put("pack", "t/textures/a.png.mcmeta", "{'animation':{'frametime':2,'frames':[0,{'index':3,'time':5}]}}")
	f.png("pack", "t/textures/b.png", 16, 40)
	f.put("pack", "t/textures/b.png.mcmeta", "{'animation':{}}")
	f.png("pack", "t/textures/c.png", 16, 64)
	f.put("pack", "t/textures/c.png.mcmeta", "{'animation':{'frames':[4,{'time':2}],'frametime':0}}")
	f.png("pack", "t/textures/d.png", 32, 16)
	f.put("pack", "t/textures/d.png.mcmeta", "{'animation':{'width':16,'frames':[1]}}")
	f.put("pack", "t/textures/e.png.mcmeta", "{'animation':{}}")
	f.png("pack", "t/textures/f.png", 16, 16)
	f.put("pack", "t/textures/f.png.mcmeta", "{'animation':")
	f.raw("pack", "t/textures/g.png", []byte("not a png"))
	f.put("pack", "t/textures/g.png.mcmeta", "{}")
	f.put("pack", "minecraft/textures/block/stone.png.mcmeta", "{'animation':{'interpolate':1}}")
	r := f.check()
	none(t, r.Failures, "textures/t:a.")
	none(t, r.Failures, "textures/t:d.")
	has(t, r.Failures, "textures/t:b.png.mcmeta: image 16x40 is not a multiple of frame size 16x16")
	has(t, r.Failures, "textures/t:c.png.mcmeta: 'frametime' must be a positive integer, not 0")
	none(t, r.Failures, "t:c.png.mcmeta: frame")
	has(t, r.Warnings, "textures/t:e.png.mcmeta: no matching texture")
	has(t, r.Failures, "textures/t:f.png.mcmeta: ")
	has(t, r.Failures, "textures/t:g.png: not a PNG")
	has(t, r.Failures, "textures/minecraft:block/stone.png.mcmeta: 'interpolate' must be true or false")
	if r.Counts["texture_metadata"] != 8 {
		t.Errorf("counts %v", r.Counts)
	}
	// Index errors appear once the shape is valid.
	section, err := parseJSON([]byte(`{"frames":[4,{"time":2}]}`))
	if err != nil {
		t.Fatal(err)
	}
	if got, want := animation(section, 16, 64), []string{"frame 0 index 4 is outside 0..3", "frame 1 needs an integer index"}; !reflect.DeepEqual(got, want) {
		t.Errorf("animation %q, want %q", got, want)
	}
}

func TestPNGSize(t *testing.T) {
	if _, _, ok := pngSize(make([]byte, 30)); ok {
		t.Error("zeros read as a PNG")
	}
}

func TestZipPack(t *testing.T) {
	f := newFixture(t)
	pack := map[string][]byte{
		"pack.mcmeta":                       []byte(`{}`),
		"assets/t/textures/item/sheet.png":  nil,
		"assets/t/items/mask.json":          []byte(`{"model":{"type":"model","model":"t:item/mask"}}`),
		"assets/t/models/item/mask.json":    []byte(`{"textures":{"sheet":"t:item/gone"}}`),
		"assets/t/models/../../escape.json": []byte(`{}`),
		"assets/Bad/items/x.json":           []byte(`{}`),
		"assets/t/items/Upper.json":         []byte(`{}`),
	}
	for name, data := range f.vanilla {
		if strings.Contains(name, "sheet") {
			pack[name] = data
		}
	}
	file := filepath.Join(f.dir, "pack.zip")
	writeZip(t, file, pack)
	r, err := Check(f.jar(), file, nil)
	if err != nil {
		t.Fatal(err)
	}
	if want := []string{"models/t:item/mask -> missing texture t:item/gone"}; !reflect.DeepEqual(r.Failures, want) {
		t.Errorf("failures %q, want %q", r.Failures, want)
	}
	if r.Counts["items"] != 1 {
		t.Errorf("counts %v", r.Counts)
	}
}

func TestPathsStayInsideThePack(t *testing.T) {
	for _, id := range []string{".:models/item.json", "..:models/item.json"} {
		if path := resourcePath(id); path != "" {
			t.Errorf("%s resolved to %s", id, path)
		}
	}
	f := newFixture(t)
	outside := filepath.Join(f.dir, "outside")
	os.MkdirAll(outside, 0o755)
	os.WriteFile(filepath.Join(outside, "secret.png"), []byte("x"), 0o644)
	os.WriteFile(filepath.Join(outside, "model.json"), []byte(`{}`), 0o644)
	f.put("pack", "t/items/a.json", "{'model':{'type':'model','model':'t:item/../../../../outside/model'}}")
	f.put("pack", "t/models/item/b.json", "{'textures':{'x':'t:../../../outside/secret'}}")
	pack := f.packDir()
	os.MkdirAll(filepath.Join(pack, "assets/t/models/item"), 0o755)
	if err := os.Symlink(filepath.Join(outside, "model.json"), filepath.Join(pack, "assets/t/models/item/link.json")); err != nil {
		t.Skip(err)
	}
	f.put("pack", "t/items/link.json", "{'model':{'type':'model','model':'t:item/link'}}")
	r := f.check()
	has(t, r.Failures, "items/t:a -> missing model t:item/../../../../outside/model")
	has(t, r.Failures, "models/t:item/b -> missing texture t:../../../outside/secret")
	has(t, r.Failures, "items/t:link -> missing model t:item/link")
	none(t, r.Failures, "models/t:item/link")
}

func TestInvalidInput(t *testing.T) {
	f := newFixture(t)
	jar := f.jar()
	if _, err := Check(jar, filepath.Join(f.dir, "missing"), nil); err == nil || !strings.HasPrefix(err.Error(), "pack: ") {
		t.Errorf("missing pack: %v", err)
	}
	notZip := filepath.Join(f.dir, "pack.txt")
	os.WriteFile(notZip, []byte("hello"), 0o644)
	if _, err := Check(jar, notZip, nil); err == nil || !strings.HasPrefix(err.Error(), "pack: ") {
		t.Errorf("non-ZIP pack: %v", err)
	}
	if _, err := Check(notZip, f.packDir(), nil); err == nil || !strings.HasPrefix(err.Error(), "client JAR: ") {
		t.Errorf("non-ZIP JAR: %v", err)
	}
	// An empty pack has nothing to report.
	r := f.check()
	if len(r.Failures) != 0 || len(r.Warnings) != 0 || len(r.Counts) != 0 || r.Failures == nil || r.Warnings == nil {
		t.Errorf("empty pack: %#v", r)
	}
}

func TestReadKnownEvents(t *testing.T) {
	dir := t.TempDir()
	if events, err := ReadKnownEvents(filepath.Join(dir, SoundEventsFile)); events != nil || err != nil {
		t.Errorf("missing file: %q %v", events, err)
	}
	file := filepath.Join(dir, SoundEventsFile)
	os.WriteFile(file, []byte("minecraft:a\r\nminecraft:b\n\n"), 0o644)
	events, err := ReadKnownEvents(file)
	if err != nil || !reflect.DeepEqual(events, []string{"minecraft:a", "minecraft:b"}) {
		t.Errorf("events %q %v", events, err)
	}
}

func TestJSONMatchesGson(t *testing.T) {
	v, err := parseJSON([]byte(`{"b":1.50,"a":[true,null,"q\"\\\n\u0001\u2028<"],"b":2}`))
	if err != nil {
		t.Fatal(err)
	}
	if got, want := v.String(), `{"b":2,"a":[true,null,"q\"\\\n\u0001\u2028<"]}`; got != want {
		t.Errorf("got %s, want %s", got, want)
	}
	for text, want := range map[string]int{"3": 3, "3.0": 3, "-2.9": -2, "4294967297": 1, "1e10": 1410065408} {
		if got := (&value{kind: jsonNumber, text: text}).int(); got != want {
			t.Errorf("int(%s) = %d, want %d", text, got, want)
		}
	}
	if _, err := parseJSON([]byte(`{} {}`)); err == nil {
		t.Error("accepted two documents")
	}
}
