package integration

import (
	"image"
	"image/color"
	"image/png"
	"os"
	"path/filepath"
	"strconv"
)

// Solid colours used by the fixture pack. Renders are shaded, so tests
// classify pixels by their nearest colour rather than matching exactly.
var (
	red     = color.NRGBA{200, 40, 40, 255}   // swatch top
	green   = color.NRGBA{40, 180, 60, 255}   // swatch south
	blue    = color.NRGBA{40, 80, 200, 255}   // swatch east
	grey    = color.NRGBA{128, 128, 128, 255} // swatch north, west and bottom
	yellow  = color.NRGBA{230, 200, 30, 255}  // marker top
	cyan    = color.NRGBA{30, 200, 210, 255}  // widget body
	orange  = color.NRGBA{240, 130, 20, 255}  // widget corner
	clear   = color.NRGBA{}
	checker = [4][4]color.NRGBA{
		{red, green, blue, clear},
		{green, blue, clear, red},
		{blue, clear, red, green},
		{clear, red, green, blue},
	}
	frames = []color.NRGBA{red, green, blue, yellow}
)

// The pack replaces stone and gold block models and adds a fixture:widget item.
// Every texture is drawn here, so no game asset is copied into the repository.
var packJSON = map[string]string{
	"pack.mcmeta": `{"pack": {"description": "agent-minecraft integration fixture", "min_format": 104, "max_format": 104}}`,
	"assets/minecraft/blockstates/stone.json":      `{"variants": {"": {"model": "fixture:block/swatch"}}}`,
	"assets/minecraft/blockstates/gold_block.json": `{"variants": {"": {"model": "fixture:block/marker"}}}`,
	"assets/fixture/models/block/swatch.json": `{
  "parent": "minecraft:block/cube",
  "textures": {
    "particle": "fixture:block/red", "up": "fixture:block/red", "down": "fixture:block/grey",
    "north": "fixture:block/grey", "south": "fixture:block/green",
    "east": "fixture:block/blue", "west": "fixture:block/grey"
  }
}`,
	"assets/fixture/models/block/marker.json": `{"parent": "minecraft:block/cube_all", "textures": {"all": "fixture:block/yellow"}}`,
	"assets/fixture/items/widget.json":        `{"model": {"type": "minecraft:model", "model": "fixture:item/widget"}}`,
	"assets/fixture/models/item/widget.json":  `{"parent": "minecraft:item/generated", "textures": {"layer0": "fixture:item/widget"}}`,
}

// writePack writes the fixture resource pack into dir.
func writePack(dir string) error {
	for name, data := range packJSON {
		if err := writeFile(filepath.Join(dir, name), []byte(data)); err != nil {
			return err
		}
	}
	textures := map[string]image.Image{
		"block/red":    solid(red, 16, 16),
		"block/green":  solid(green, 16, 16),
		"block/blue":   solid(blue, 16, 16),
		"block/grey":   solid(grey, 16, 16),
		"block/yellow": solid(yellow, 16, 16),
		"block/checker": draw(4, 4, func(x, y int) color.NRGBA {
			return checker[y][x]
		}),
		// A vertical strip of four 4×4 animation frames.
		"block/strip": draw(4, 16, func(x, y int) color.NRGBA {
			return frames[y/4]
		}),
		// A cyan square with an orange top-left corner on a transparent background.
		"item/widget": draw(16, 16, func(x, y int) color.NRGBA {
			switch {
			case x < 4 || x > 11 || y < 4 || y > 11:
				return clear
			case x < 6 && y < 6:
				return orange
			default:
				return cyan
			}
		}),
	}
	for name, img := range textures {
		if err := writePNG(filepath.Join(dir, "assets", "fixture", "textures", name+".png"), img); err != nil {
			return err
		}
	}
	return nil
}

// worldTSV is a 5×5 stone floor at Y 0 with a gold block on its centre.
func worldTSV() string {
	var s string
	for z := -2; z <= 2; z++ {
		for x := -2; x <= 2; x++ {
			s += strconv.Itoa(x) + "\t0\t" + strconv.Itoa(z) + "\tminecraft:stone\t15\n"
		}
	}
	return "# integration fixture\n" + s + "0\t1\t0\tminecraft:gold_block\t15\n"
}

func solid(c color.NRGBA, w, h int) image.Image {
	return draw(w, h, func(int, int) color.NRGBA { return c })
}

func draw(w, h int, f func(x, y int) color.NRGBA) image.Image {
	img := image.NewNRGBA(image.Rect(0, 0, w, h))
	for y := 0; y < h; y++ {
		for x := 0; x < w; x++ {
			img.SetNRGBA(x, y, f(x, y))
		}
	}
	return img
}

func writePNG(path string, img image.Image) error {
	if err := os.MkdirAll(filepath.Dir(path), 0o755); err != nil {
		return err
	}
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

func writeFile(path string, data []byte) error {
	if err := os.MkdirAll(filepath.Dir(path), 0o755); err != nil {
		return err
	}
	return os.WriteFile(path, data, 0o644)
}
