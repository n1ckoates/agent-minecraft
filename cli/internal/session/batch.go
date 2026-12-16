package session

import (
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
	"unicode"
	"unicode/utf16"

	"github.com/n1ckoates/agent-minecraft/cli/internal/recording"
)

var frameFile = regexp.MustCompile(`^frame-[0-9]+\.png$`)

type step struct {
	args []string
	dest string
}

func parseStep(a []string) (step, error) {
	if len(a) == 0 {
		return step{}, errors.New("empty step")
	}
	n := len(a)
	invalid := fmt.Errorf("invalid arguments for %s, see --help", a[0])
	switch a[0] {
	case "command":
		cmd := strings.TrimPrefix(strings.Join(a[1:], " "), "/")
		if strings.TrimSpace(cmd) == "" || len(utf16.Encode([]rune(cmd))) > 256 || strings.IndexFunc(cmd, unicode.IsControl) >= 0 {
			return step{}, invalid
		}
		a = []string{"command", cmd}
	case "screenshot":
		if n != 2 || !strings.HasSuffix(a[1], ".png") {
			return step{}, invalid
		}
		path, err := filepath.Abs(a[1])
		if err != nil {
			return step{}, err
		}
		if err := os.MkdirAll(filepath.Dir(path), 0755); err != nil {
			return step{}, err
		}
		return step{a[:1], path}, nil
	case "events":
		if !(n == 1 || n == 2 && a[1] == "clear" || n == 3 && a[1] == "--since") {
			return step{}, invalid
		}
	case "wait":
		if n < 2 {
			return step{}, invalid
		}
		switch a[1] {
		case "ready", "menu", "pack":
			if n != 2 {
				return step{}, invalid
			}
		case "world", "screen", "ticks", "item":
			if n != 3 {
				return step{}, invalid
			}
		case "entity", "effect":
			if n != 3 && !(n == 4 && a[3] == "--gone") {
				return step{}, invalid
			}
		case "block":
			if n != 6 {
				return step{}, invalid
			}
		case "position":
			if n != 5 && !(n == 7 && a[5] == "--radius") {
				return step{}, invalid
			}
		case "chat", "sound":
			end := n
			if a[n-1] == "--new" {
				end--
			} else if n >= 4 && a[n-2] == "--since" {
				end -= 2
			}
			if end < 3 || a[1] == "sound" && end != 3 || strings.TrimSpace(strings.Join(a[2:end], " ")) == "" {
				return step{}, invalid
			}
			a = append([]string{"wait", a[1], strings.Join(a[2:end], " ")}, a[end:]...)
		default:
			return step{}, invalid
		}
	case "look-at":
		if !(n == 4 && a[1] != "entity" || n == 3 && a[1] == "entity") {
			return step{}, invalid
		}
	case "move":
		if n != 3 {
			return step{}, invalid
		}
		switch a[1] {
		case "forward", "back", "left", "right", "jump":
		default:
			return step{}, invalid
		}
	case "type":
		if n < 2 {
			return step{}, invalid
		}
		a = []string{"type", strings.Join(a[1:], " ")}
	case "mouse":
		if n < 3 || (a[1] != "move" && a[1] != "click" && a[1] != "down" && a[1] != "up" && a[1] != "scroll") {
			return step{}, invalid
		}
	default:
		counts := map[string]int{"snapshot": 1, "attack": 1, "use": 1, "slot": 2, "press": 2, "keydown": 2, "keyup": 2, "look": 3, "block": 4}
		if counts[a[0]] != n {
			return step{}, invalid
		}
	}
	return step{a, ""}, nil
}

func (st step) publish(dir string, row object) error {
	if st.dest == "" || row["error"] != nil {
		return nil
	}
	file, _ := row["file"].(string)
	if !frameFile.MatchString(file) {
		return errors.New("unexpected screenshot path")
	}
	if err := recording.MoveFile(filepath.Join(dir, file), st.dest); err != nil {
		return err
	}
	delete(row, "file")
	row["path"] = st.dest
	return nil
}

func parseBatch(args []string, input io.Reader) ([]step, bool, error) {
	var commands [][]string
	bail := false
	for _, line := range args {
		if line == "--bail" {
			bail = true
			continue
		}
		if line == "--json" {
			continue
		}
		line = strings.TrimSpace(line)
		a := strings.Fields(line)
		if len(a) > 1 && (a[0] == "command" || a[0] == "type" || a[0] == "screenshot") {
			a = []string{a[0], strings.TrimSpace(line[len(a[0]):])}
		}
		commands = append(commands, a)
	}
	if len(commands) == 0 {
		if f, ok := input.(*os.File); ok {
			if info, e := f.Stat(); e == nil && info.Mode()&os.ModeCharDevice != 0 {
				return nil, false, errors.New("supply commands or pipe JSON into batch")
			}
		}
		d := json.NewDecoder(input)
		d.UseNumber()
		var rows [][]any
		if err := d.Decode(&rows); err != nil || d.Decode(new(any)) != io.EOF {
			return nil, false, errors.New("expected JSON array of argument arrays")
		}
		for _, row := range rows {
			var a []string
			for _, v := range row {
				switch v.(type) {
				case string, json.Number:
					a = append(a, fmt.Sprint(v))
				default:
					return nil, false, errors.New("expected string or number")
				}
			}
			commands = append(commands, a)
		}
	}
	if len(commands) == 0 || len(commands) > 256 {
		return nil, false, errors.New("batch needs 1–256 commands")
	}
	steps := make([]step, len(commands))
	for i, cmd := range commands {
		st, err := parseStep(cmd)
		if err != nil {
			return nil, false, fmt.Errorf("step %d: %w", i+1, err)
		}
		steps[i] = st
	}
	return steps, bail, nil
}

func (s *Session) batch(args []string, input io.Reader) (object, error) {
	steps, bail, err := parseBatch(args, input)
	if err != nil {
		return nil, err
	}
	commands := make([][]string, len(steps))
	for i, st := range steps {
		commands[i] = st.args
	}
	wire, err := json.Marshal(commands)
	if err != nil {
		return nil, err
	}
	reply, err := s.request([]string{"batch", strconv.FormatBool(bail), string(wire)})
	if err != nil {
		return nil, err
	}
	rows, ok := reply["results"].([]any)
	if !ok || len(rows) > len(steps) {
		return nil, errors.New("invalid batch reply")
	}
	for i, r := range rows {
		row, ok := r.(object)
		if !ok {
			return nil, errors.New("invalid batch row")
		}
		if err := steps[i].publish(s.dir, row); err != nil {
			row["error"] = err.Error()
			reply["ok"] = false
		}
	}
	return reply, nil
}
