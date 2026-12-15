package main

import (
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"os"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
	"time"
)

const help = `agent-minecraft [--session NAME] COMMAND
  --version                            report the tool and pinned game versions
  install                              verify or install shared Minecraft and Fabric files
  launch [--foreground] [--headed] [--player NAME]
  sessions                             list running clients
  connect 127.0.0.1[:PORT]             join trusted local server, accept its packs
  disconnect | reconnect | close       return to menu, rejoin, or quit
  snapshot                             read client state, HUD, target, tab and entities
  events [--since CURSOR] | events clear
  block X Y Z                          inspect a loaded block in the client
  wait menu | ready | pack | ticks N   wait for startup, play, pack load or 1–400 ticks
  wait item ID | world ID | screen CLASS
  wait entity TYPE | effect ID         append --gone to wait for removal
  wait chat TEXT | sound ID            append --new or --since CURSOR for fresh events
  wait block X Y Z ID | position X Y Z [--radius N]
  command 'example args'               send a server command
  look YAW PITCH | look-at X Y Z | look-at entity ID
  slot 1-9 | use | attack              select slot, right-click, left-click
  move DIRECTION N                     hold movement for 1–400 ticks
  keydown KEY | keyup KEY | keyup all  hold or release a binding
  press KEY                            tap a key
  type TEXT                            type into the focused GUI field
  mouse move X Y | mouse scroll AMOUNT
  mouse click|down|up BUTTON [X Y]     GUI units, add --px for screenshot pixels
  screenshot FILE.png                  save framebuffer
  record start FILE.mp4|FILE.webm [--fps 1-60] [--contact-sheet]
  record stop                          finalize recording
  batch [--bail] "cmd" ...             timed steps, or JSON arrays via stdin
Set MINECRAFT_HOME to override the launcher cache directory (absolute path).
Default session is "default". Launch hides the window unless --headed is specified.
`

var toolVersion = "dev" // supplied by Gradle

type object = map[string]any

var sessionName = regexp.MustCompile(`^[a-zA-Z0-9_-]{1,24}$`)
var loopback = regexp.MustCompile(`^(localhost|127\.0\.0\.1)(:([0-9]{1,5}))?$`)

func port(address string) (string, error) {
	match := loopback.FindStringSubmatch(address)
	if match == nil {
		return "", errors.New("expected localhost[:PORT] or 127.0.0.1[:PORT]")
	}
	if match[3] == "" {
		return "25565", nil
	}
	n, _ := strconv.Atoi(match[3])
	if n < 1 || n > 65535 {
		return "", errors.New("invalid port")
	}
	return strconv.Itoa(n), nil
}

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
		if len(args) < 3 || !sessionName.MatchString(args[1]) {
			return errors.New("expected --session NAME COMMAND (1–24 letters, digits, _ or -)")
		}
		name, args = args[1], args[2:]
	}
	if len(args) == 0 || args[0] == "-h" || args[0] == "--help" || args[0] == "help" {
		fmt.Print(help)
		return nil
	}
	root := os.Getenv("AGENT_MINECRAFT_ROOT")
	if root == "" {
		exe, err := os.Executable()
		if err != nil {
			return err
		}
		root = filepath.Join(filepath.Dir(exe), "../../../..")
	}
	s := newSession(root, name)
	result, err := s.execute(args)
	if err != nil {
		return err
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
	if s.child != nil {
		return s.waitForeground()
	}
	return nil
}

func (s *session) execute(a []string) (object, error) {
	switch a[0] {
	case "--version", "install", "sessions", "close", "disconnect", "reconnect":
		if len(a) != 1 {
			return nil, fmt.Errorf("usage: %s", a[0])
		}
		switch a[0] {
		case "--version":
			p, err := readRelease(s.root)
			if err != nil {
				return nil, err
			}
			return object{"tool": "agent-minecraft", "version": toolVersion, "minecraft": p.minecraftVersion, "fabricLoader": p.loaderVersion, "java": p.java}, nil
		case "install":
			rt, err := s.runtime()
			if err != nil {
				return nil, err
			}
			// The build consumes the launcher's exact ordered classpath, never the cache directory.
			if out := os.Getenv("AGENT_BUILD_CLASSPATH"); out != "" {
				err = os.WriteFile(out, []byte(strings.Join(rt.Classpath, string(os.PathListSeparator))), 0644)
			}
			return object{"ok": true}, err
		case "sessions":
			return listSessions(s.root)
		case "close":
			pid := s.pid()
			result, err := s.request(a)
			if err == nil {
				err = s.waitExit(pid)
			}
			return result, err
		default:
			return s.request(a)
		}
	case "launch":
		return s.launch(a[1:])
	case "connect":
		if len(a) != 2 {
			return nil, errors.New("usage: connect localhost[:PORT]")
		}
		p, err := port(a[1])
		if err != nil {
			return nil, err
		}
		return s.request([]string{"connect", p})
	case "record":
		wire, err := recordArgs(a, s.root)
		if err != nil {
			return nil, err
		}
		result, err := s.request(wire)
		if err == nil && a[1] == "stop" {
			err = finishRecording(result, s.dir, s.root)
		}
		return result, err
	case "batch":
		return s.batch(a[1:], os.Stdin)
	}
	step, err := parseStep(a)
	if err != nil {
		return nil, err
	}
	result, err := s.request(step.args)
	if err == nil {
		err = step.publish(s.dir, result)
	}
	return result, err
}

func (s *session) request(args []string) (object, error) {
	deadline := time.Now().Add(70 * time.Second)
	if args[0] == "batch" {
		deadline = time.Now().Add(140 * time.Second)
	}
	var conn net.Conn
	for {
		c, err := net.DialTimeout("unix", s.socket, 2*time.Second)
		if err == nil {
			conn = c
			break
		}
		if args[0] != "wait" || args[1] != "menu" || time.Until(deadline) < 10*time.Second {
			return nil, fmt.Errorf("session unavailable, run launch first (%s): %w", s.log, err)
		}
		time.Sleep(100 * time.Millisecond)
	}
	defer conn.Close()
	if err := conn.SetDeadline(deadline); err != nil {
		return nil, err
	}
	if err := json.NewEncoder(conn).Encode(args); err != nil {
		return nil, err
	}
	var reply object
	if err := json.NewDecoder(conn).Decode(&reply); err != nil {
		return nil, fmt.Errorf("client reply failed, see %s: %w", s.log, err)
	}
	if msg, ok := reply["error"].(string); ok {
		return nil, errors.New(msg)
	}
	return reply, nil
}
