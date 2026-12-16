package preview

import (
	"bytes"
	"crypto/sha256"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"slices"
	"strings"

	"github.com/n1ckoates/agent-minecraft/cli/internal/minecraft"
)

// Options supplies what the renderer needs from the CLI.
type Options struct {
	Root      string                            // state directory, renderers are cached in Root/.runtime/renderers
	Renderer  []byte                            // the preview JAR, nil outside a Gradle build
	Resources func() (minecraft.Runtime, error) // resolves only the client JAR
	Vanilla   func() (minecraft.Runtime, error) // resolves the vanilla classpath and client JAR
}

// Share one immutable renderer per build, including across concurrent npx invocations.
func rendererPath(root string, data []byte) (string, error) {
	if len(data) == 0 {
		return "", errors.New("missing embedded renderer, run ./gradlew installDist")
	}
	dir := filepath.Join(root, ".runtime", "renderers")
	path := filepath.Join(dir, fmt.Sprintf("%x.jar", sha256.Sum256(data)))
	if cached, err := os.ReadFile(path); err == nil && bytes.Equal(data, cached) {
		return path, nil
	}
	if err := os.MkdirAll(dir, 0700); err != nil {
		return "", err
	}
	f, err := os.CreateTemp(dir, ".preview-*")
	if err != nil {
		return "", err
	}
	defer os.Remove(f.Name())
	_, err = f.Write(data)
	if closeErr := f.Close(); err == nil {
		err = closeErr
	}
	if err != nil {
		return "", err
	}
	return path, os.Rename(f.Name(), path)
}

// Run prints the preview help or executes a command.
func Run(args []string, opts Options) error {
	if len(args) == 0 || args[0] == "help" || args[0] == "-h" || slices.Contains(args, "--help") {
		fmt.Print(Help)
		return nil
	}
	return run(args, opts)
}

// resolve verifies only the client JAR for reading vanilla resources. Java previews
// also get the renderer followed by the installer's ordered vanilla classpath.
func (opts Options) resolve(needsJava bool) (string, string, error) {
	if !needsJava {
		rt, err := opts.Resources()
		return rt.ClientJar, "", err
	}
	rt, err := opts.Vanilla()
	if err != nil {
		return "", "", err
	}
	jar, err := rendererPath(opts.Root, opts.Renderer)
	if err != nil {
		return "", "", err
	}
	return rt.ClientJar, strings.Join(append([]string{jar}, rt.Classpath...), string(os.PathListSeparator)), nil
}

const Help = `agent-minecraft preview • offline Minecraft Java previews
  --version                            report tool, Minecraft and Java versions
  world INPUT OUT.png X Y Z YAW PITCH [--feet] [--size 800x500] [--time night|day]
        [--fov 70] [--brightness 0.5] [--fullbright] [--samples 3] [--distance N]
        INPUT is a TSV, structure .nbt, Sponge .schem, world or dimension directory, region directory or .mca.
  world INPUT --views VIEWS.json --out DIR [--contact-sheet] [world options and --effects]
        VIEWS.json is a JSON array of {"name": "hall", "position": [X, Y, Z], "yaw": 180, "pitch": -6}.
        A record may also set feet, size ("WxH"), fov, samples, time, brightness, fullbright,
        distance, effects (null for none) and ticks. Writes DIR/NAME.png per view, plus
        DIR/contact-sheet.png with --contact-sheet. Reads and bakes the input once for nearby views.
  block STATE OUT.png [--yaw 150] [--pitch 25] [--size 512x512] [--samples 3]
  item ID OUT.png [--view turntable|firstperson|thirdperson|gui|head]
        [--yaw DEGREES] [--pitch DEGREES] [--cooldown 0..1] [--flag] [--size WxH]
  model ID OUT.png   same views, directly load models/<path>.json
  texture ID_OR_FILE.png OUT.png [--scale 1..128] [--frame N]
        A local PNG needs no Java or Minecraft files. IDs read only the verified client JAR.
  effect ID[,ID...] IMAGE.png OUT.png [--depth METERS] [--switch IMAGE.png --at TICK]
  check --pack DIR_OR_ZIP [--backend vulkan|opengl]
        Validate models, textures, items, blockstates, sounds, animations and post effects.
        Reference checks require strict JSON and read up to 64 MiB per resource.
        effect and check start a GPU worker with Minecraft's shader code, which times out after 180s.

CPU renders and TSV inspection run without Java. Saved worlds, NBT, schematics,
pack checks and GPU effects use Java 25.
Set MINECRAFT_HOME to override the launcher cache directory (absolute path).
Add --pack DIR_OR_ZIP to layer a resource pack over vanilla. IDs default to minecraft:.
Use --effects ID[,ID...] on world or block for depth-aware post effects.
For effects, use --ticks 10 or e.g. --ticks 0,3,8,15 for a contact sheet,
--start 100 for the initial game tick and --backend vulkan (default) or opengl.
Outputs PNGs and a JSON result. Camera coordinates are eye positions unless --feet is set.

  inspect INPUT X Y Z   exact stored block state, light, biome and block entity
  slice INPUT --y Y --out OUT.png [--from X,Z --to X,Z | --center X,Z --radius R]
        [--depth 8] [--scale 1..64] [--pack DIR_OR_ZIP]
        Top-down plan of layer Y, north up. Air shows what is up to --depth below.
`
