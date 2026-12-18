// Command agent-minecraft controls live Minecraft clients and renders offline previews.
package main

import (
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"

	"github.com/n1ckoates/agent-minecraft/cli/internal/bundle"
	"github.com/n1ckoates/agent-minecraft/cli/internal/minecraft"
	"github.com/n1ckoates/agent-minecraft/cli/internal/preview"
	"github.com/n1ckoates/agent-minecraft/cli/internal/session"
	"github.com/n1ckoates/agent-minecraft/cli/internal/version"
)

const help = `agent-minecraft [--session NAME] COMMAND
  --version                            report the tool and pinned game versions
  preview --help                       inspect and render offline without starting a client
  install                              verify or install shared Minecraft and Fabric files
  launch [--foreground] [--headed] [--player NAME]
  sessions                             list running clients
  dashboard start [--port PORT] | stop watch local sessions and command results
  connect 127.0.0.1[:PORT]             join trusted local server, accept its packs
  disconnect | reconnect | close       return to menu, rejoin, or quit
  scan [ID] --radius N                 read a cube around the player (1–32)
  scan [ID] --from X,Y,Z --to X,Y,Z    read inclusive bounds within build height
  snapshot                             compact state, refs @e entity @b block @w widget @s slot
  inspect @REF | inspect X Y Z         details behind a ref, or a client block by position
  events [--since CURSOR]              chat, sound, entity and world events since a cursor
  events clear                         clear the event history
  wait menu | ready | pack | ticks N   wait for startup, play, pack load or 1–400 ticks
  wait frame | grounded | stationary   next rendered frame, on ground, or still for a tick
  wait item ID | world ID | screen CLASS | entity TYPE | effect ID
  wait block X Y Z ID | position X Y Z [--radius N]
                                       item to block waits accept --gone
  wait event chat TEXT | sound ID | TYPE
                                       events after the request or batch began,
                                       or after --since CURSOR
                                       waits accept --timeout MS (default 60000)
  command 'example args'               send a server command
  look YAW PITCH | look-at X Y Z | look-at @REF
  wait crosshair @REF                  wait until a block or entity is under the crosshair
  slot N | slot @sN                    select a hotbar slot (1–9)
  use [@REF] | attack [@REF]           aim and right/left click, or use the current aim
  hover @REF | click @REF [--right] [--shift]
                                       point at or click a widget or slot
  fill @REF TEXT                       replace an editable field's contents
  move DIRECTION N                     hold movement for 1–400 ticks
  keydown KEY | keyup KEY | keyup all  hold or release a binding
  press KEY                            tap a key
  type TEXT                            type into the focused GUI field
  mouse move X Y | mouse scroll AMOUNT
  mouse click|down|up BUTTON [X Y]     GUI units, add --px for screenshot pixels
  options | options NAME VALUE         list client options or change one, e.g. fov 90
  screenshot FILE.png [--annotate]     save framebuffer with optional ref labels
  record start FILE.mp4|FILE.webm [--fps 1-60] [--contact-sheet]
  record stop                          finalize recording
  batch [--continue] "cmd" ...         timed steps, or JSON arrays via stdin;
                                       stops at the first failure unless --continue
Set MINECRAFT_HOME to override the launcher cache directory (absolute path).
Default session is "default". Launch hides the window unless --headed is specified.
`

type object = map[string]any

var errBatch = errors.New("batch failed")

func main() {
	if err := run(os.Args[1:]); err != nil {
		if !errors.Is(err, errBatch) {
			json.NewEncoder(os.Stderr).Encode(object{"error": err.Error()})
		}
		os.Exit(1)
	}
}

func run(args []string) error {
	name := "default"
	if len(args) > 0 && args[0] == "--session" {
		if len(args) < 3 || !session.ValidName(args[1]) {
			return errors.New("expected --session NAME COMMAND (1–24 letters, digits, _ or -)")
		}
		name, args = args[1], args[2:]
	}
	if len(args) == 0 || args[0] == "-h" || args[0] == "--help" || args[0] == "help" {
		fmt.Print(help)
		return nil
	}
	root, err := stateHome()
	if err != nil {
		return err
	}
	install := func(mode minecraft.Mode) func() (minecraft.Runtime, error) {
		return func() (minecraft.Runtime, error) { return installRuntime(root, mode) }
	}
	if args[0] == "preview" {
		if len(args) == 2 && args[1] == "--version" {
			args = args[1:]
		} else {
			return preview.Run(args[1:], preview.Options{
				Root: root, Renderer: bundle.PreviewJar,
				Resources: install(minecraft.Resources),
				Vanilla:   install(minecraft.Vanilla),
			})
		}
	}
	s := session.New(root, name, install(minecraft.FullClient), bundle.ModJar)
	var result object
	switch args[0] {
	case "dashboard":
		result, err = session.Dashboard(root, args[1:])
	case "--version", "install":
		if len(args) != 1 {
			return fmt.Errorf("usage: %s", args[0])
		}
		if args[0] == "install" {
			_, err = installRuntime(root, minecraft.FullClient)
			result = object{"ok": true}
		} else {
			var p version.Release
			if p, err = release(); err == nil {
				result = object{"tool": "agent-minecraft", "version": p.Tool, "minecraft": p.Minecraft, "fabricLoader": p.FabricLoader, "java": p.Java}
			}
		}
	default:
		result, err = s.Execute(args)
	}
	if err != nil {
		return err
	}
	if result == nil {
		return nil
	}
	out := json.NewEncoder(os.Stdout)
	if rows, ok := result["results"]; ok {
		if err := out.Encode(rows); err != nil {
			return err
		}
		if result["ok"] != true {
			return errBatch
		}
		return nil
	}
	if err := out.Encode(result); err != nil {
		return err
	}
	return s.WaitForeground()
}

// State stays writable across npx installs, upgrades and different working directories.
func stateHome() (string, error) {
	if dir := os.Getenv("AGENT_MINECRAFT_HOME"); dir != "" {
		if !filepath.IsAbs(dir) || strings.ContainsRune(dir, os.PathListSeparator) {
			return "", errors.New("AGENT_MINECRAFT_HOME must be absolute and contain no classpath separator")
		}
		return filepath.Clean(dir), nil
	}
	home, err := os.UserHomeDir()
	if err != nil {
		return "", err
	}
	return filepath.Join(home, ".agent-minecraft"), nil
}

func release() (version.Release, error) {
	if bundle.Metadata == nil {
		return version.Release{}, errors.New("missing embedded release metadata, run ./gradlew installDist")
	}
	return version.Parse(bundle.Metadata)
}

func installRuntime(root string, mode minecraft.Mode) (minecraft.Runtime, error) {
	p, err := release()
	if err != nil {
		return minecraft.Runtime{}, err
	}
	shared, err := minecraft.Home()
	if err != nil {
		return minecraft.Runtime{}, err
	}
	return minecraft.Installer{Release: p, Launcher: shared, Private: filepath.Join(root, ".runtime")}.Install(mode)
}
