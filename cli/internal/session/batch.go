package session

import (
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"unicode"
	"unicode/utf16"

	"github.com/n1ckoates/agent-minecraft/cli/internal/recording"
)

var frameFile = regexp.MustCompile(`^frame-[0-9]+\.png$`)

type step struct {
	req     request
	dest    string
	command string
}

// parseStep checks CLI syntax and builds the request. The client checks
// values such as slot numbers and tick counts against game rules.
func parseStep(a []string) (step, error) {
	if len(a) == 0 {
		return step{}, errors.New("empty step")
	}
	n := len(a)
	invalid := fmt.Errorf("invalid arguments for %s, see --help", a[0])
	r := request{Op: a[0]}
	switch a[0] {
	case "scan":
		args := a[1:]
		if len(args) > 0 && !strings.HasPrefix(args[0], "-") {
			r.Value = args[0]
			args = args[1:]
		}
		switch {
		case len(args) == 2 && args[0] == "--radius":
			r.Radius = args[1]
		case len(args) == 4 && args[0] == "--from" && args[2] == "--to":
			for _, corner := range []string{args[1], args[3]} {
				xyz := strings.Split(corner, ",")
				if len(xyz) != 3 {
					return step{}, invalid
				}
				r.At = append(r.At, xyz...)
			}
		default:
			return step{}, invalid
		}
	case "command":
		cmd := strings.TrimPrefix(strings.Join(a[1:], " "), "/")
		if strings.TrimSpace(cmd) == "" || len(utf16.Encode([]rune(cmd))) > 256 || strings.IndexFunc(cmd, unicode.IsControl) >= 0 {
			return step{}, invalid
		}
		r.Text = cmd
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
		return step{req: r, dest: path}, nil
	case "events":
		switch {
		case n == 1:
		case n == 2 && a[1] == "clear":
			r.Clear = true
		case n == 3 && a[1] == "--since":
			r.Since = a[2]
		default:
			return step{}, invalid
		}
	case "wait":
		if n < 2 {
			return step{}, invalid
		}
		r.Condition = a[1]
		switch a[1] {
		case "ready", "menu", "pack":
			if n != 2 {
				return step{}, invalid
			}
		case "ticks":
			if n != 3 {
				return step{}, invalid
			}
			r.Ticks = a[2]
		case "world", "screen", "item":
			if n != 3 {
				return step{}, invalid
			}
			r.Value = a[2]
		case "entity", "effect":
			if n != 3 && !(n == 4 && a[3] == "--gone") {
				return step{}, invalid
			}
			r.Value, r.Gone = a[2], n == 4
		case "block":
			if n != 6 {
				return step{}, invalid
			}
			r.At, r.Value = a[2:5], a[5]
		case "position":
			if n != 5 && !(n == 7 && a[5] == "--radius") {
				return step{}, invalid
			}
			r.At = a[2:5]
			if n == 7 {
				r.Radius = a[6]
			}
		case "chat", "sound":
			end := n
			if a[n-1] == "--new" {
				end--
				r.New = true
			} else if n >= 4 && a[n-2] == "--since" {
				end -= 2
				r.Since = a[n-1]
			}
			if end < 3 || a[1] == "sound" && end != 3 || strings.TrimSpace(strings.Join(a[2:end], " ")) == "" {
				return step{}, invalid
			}
			r.Value = strings.Join(a[2:end], " ")
		default:
			return step{}, invalid
		}
	case "look-at":
		switch {
		case n == 4 && a[1] != "entity":
			r.At = a[1:4]
		case n == 3 && a[1] == "entity":
			r.Entity = a[2]
		default:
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
		r.Key, r.Ticks = a[1], a[2]
	case "type":
		if n < 2 {
			return step{}, invalid
		}
		r.Text = strings.Join(a[1:], " ")
	case "mouse":
		if n < 3 || (a[1] != "move" && a[1] != "click" && a[1] != "down" && a[1] != "up" && a[1] != "scroll") {
			return step{}, invalid
		}
		r.Args = a[1:]
	default:
		counts := map[string]int{"snapshot": 1, "attack": 1, "use": 1, "slot": 2, "press": 2, "keydown": 2, "keyup": 2, "look": 3, "block": 4}
		if counts[a[0]] != n {
			return step{}, invalid
		}
		switch a[0] {
		case "slot":
			r.Slot = a[1]
		case "press", "keydown", "keyup":
			r.Key = a[1]
		case "look":
			r.Yaw, r.Pitch = a[1], a[2]
		case "block":
			r.At = a[1:4]
		}
	}
	return step{req: r}, nil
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
		st.command = strings.Join(cmd, " ")
		if st.req.Op == "command" {
			st.command = "command " + st.req.Text
		}
		steps[i] = st
	}
	return steps, bail, nil
}

func (s *Session) batch(args []string, input io.Reader) (result object, failure error) {
	steps, bail, err := parseBatch(args, input)
	display := append([]string{"batch"}, args...)
	if err == nil {
		display = []string{"batch"}
		if bail {
			display = append(display, "--bail")
		}
		for _, step := range steps {
			display = append(display, fmt.Sprintf("%q", step.command))
		}
	}
	finish := s.observe(display)
	defer func() { finish(result, failure) }()
	if err != nil {
		return nil, err
	}
	batch := request{Op: "batch", Bail: bail, Steps: make([]request, len(steps))}
	for i, st := range steps {
		batch.Steps[i] = st.req
	}
	reply, err := s.request(batch)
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
