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
		if n == 3 && a[2] == "--annotate" {
			r.Annotate = true
		} else if n != 2 {
			return step{}, invalid
		}
		if !strings.HasSuffix(a[1], ".png") {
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
		if a[1] == "ticks" {
			if n != 3 {
				return step{}, invalid
			}
			r.Ticks = a[2]
			break
		}
		rest, ok := waitOptions(&r, a[2:])
		if !ok {
			return step{}, invalid
		}
		switch a[1] {
		case "ready", "menu", "pack", "frame", "grounded", "stationary":
			ok = len(rest) == 0
		case "item", "world", "screen", "entity", "effect", "crosshair":
			ok = len(rest) == 1
			if ok {
				r.Value = rest[0]
			}
		case "block":
			ok = len(rest) == 4
			if ok {
				r.At, r.Value = rest[:3], rest[3]
			}
		case "position":
			ok = len(rest) == 3
			r.At = rest
		case "event":
			// Chat matches text and sound an ID. Other event types take no value.
			ok = len(rest) > 0
			if ok {
				r.Type = rest[0]
				switch r.Type {
				case "chat":
					r.Value = strings.Join(rest[1:], " ")
					ok = strings.TrimSpace(r.Value) != ""
				case "sound":
					ok = len(rest) == 2
					r.Value = rest[len(rest)-1]
				default:
					ok = len(rest) == 1
				}
			}
		default:
			ok = false
		}
		if !ok {
			return step{}, invalid
		}
	case "inspect":
		switch {
		case n == 2 && strings.HasPrefix(a[1], "@"):
			r.Ref = a[1]
		case n == 4:
			r.At = a[1:4]
		default:
			return step{}, invalid
		}
	case "look-at":
		switch {
		case n == 4 && a[1] != "entity":
			r.At = a[1:4]
		case n == 2 && strings.HasPrefix(a[1], "@"):
			r.Ref = a[1]
		default:
			return step{}, invalid
		}
	case "use", "attack":
		if n == 2 && strings.HasPrefix(a[1], "@") {
			r.Ref = a[1]
		} else if n != 1 {
			return step{}, invalid
		}
	case "slot":
		if n != 2 {
			return step{}, invalid
		}
		if strings.HasPrefix(a[1], "@") {
			r.Ref = a[1]
		} else {
			r.Slot = a[1]
		}
	case "click", "hover", "fill":
		if n < 2 || !strings.HasPrefix(a[1], "@") {
			return step{}, invalid
		}
		r.Ref = a[1]
		switch a[0] {
		case "fill":
			if n < 3 {
				return step{}, invalid
			}
			r.Text = strings.Join(a[2:], " ")
		case "hover":
			if n != 2 {
				return step{}, invalid
			}
		case "click":
			for _, arg := range a[2:] {
				switch {
				case arg == "--right" && !r.Right:
					r.Right = true
				case arg == "--shift" && !r.Shift:
					r.Shift = true
				default:
					return step{}, invalid
				}
			}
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
	case "options":
		switch {
		case n == 1:
		case n == 3:
			r.Name, r.Value = a[1], a[2]
		default:
			return step{}, invalid
		}
	case "mouse":
		if n < 3 || (a[1] != "move" && a[1] != "click" && a[1] != "down" && a[1] != "up" && a[1] != "scroll") {
			return step{}, invalid
		}
		r.Args = a[1:]
	default:
		counts := map[string]int{"snapshot": 1, "press": 2, "keydown": 2, "keyup": 2, "look": 3}
		if counts[a[0]] != n {
			return step{}, invalid
		}
		switch a[0] {
		case "press", "keydown", "keyup":
			r.Key = a[1]
		case "look":
			r.Yaw, r.Pitch = a[1], a[2]
		}
	}
	return step{req: r}, nil
}

// waitOptions reads trailing wait options. Each may appear once and only on
// the conditions it applies to.
func waitOptions(r *request, a []string) ([]string, bool) {
	gone := map[string]bool{"item": true, "world": true, "screen": true, "entity": true, "effect": true, "block": true}
	for k := len(a); k > 0; k = len(a) {
		switch {
		case a[k-1] == "--gone":
			if r.Gone || !gone[r.Condition] {
				return nil, false
			}
			r.Gone, a = true, a[:k-1]
		case k < 2:
			return a, !strings.HasPrefix(a[0], "--")
		case a[k-2] == "--timeout" && r.Timeout == "":
			r.Timeout, a = a[k-1], a[:k-2]
		case a[k-2] == "--since" && r.Condition == "event" && r.Since == "":
			r.Since, a = a[k-1], a[:k-2]
		case a[k-2] == "--radius" && r.Condition == "position" && r.Radius == "":
			r.Radius, a = a[k-1], a[:k-2]
		default:
			return a, !strings.HasPrefix(a[k-1], "--") && !strings.HasPrefix(a[k-2], "--")
		}
	}
	return a, true
}

func (st step) publish(dir string, row object) error {
	if st.dest == "" || row["error"] != nil {
		return nil
	}
	file, _ := row["file"].(string)
	if !frameFile.MatchString(file) {
		return errors.New("unexpected screenshot path")
	}
	src := filepath.Join(dir, file)
	if st.req.Annotate {
		rows, ok := row["annotations"].([]any)
		if !ok {
			return errors.New("missing annotations")
		}
		if err := annotate(src, rows); err != nil {
			return err
		}
	}
	if err := recording.MoveFile(src, st.dest); err != nil {
		return err
	}
	delete(row, "file")
	row["path"] = st.dest
	return nil
}

func parseBatch(args []string, input io.Reader) ([]step, bool, error) {
	var commands [][]string
	keepGoing := false
	for _, line := range args {
		if line == "--continue" {
			keepGoing = true
			continue
		}
		if line == "--json" {
			continue
		}
		line = strings.TrimSpace(line)
		a := strings.Fields(line)
		if len(a) > 1 && (a[0] == "command" || a[0] == "type" || a[0] == "screenshot") {
			rest := strings.TrimSpace(line[len(a[0]):])
			if a[0] == "screenshot" && strings.HasSuffix(rest, " --annotate") {
				a = []string{a[0], strings.TrimSpace(strings.TrimSuffix(rest, " --annotate")), "--annotate"}
			} else {
				a = []string{a[0], rest}
			}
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
	return steps, keepGoing, nil
}

func (s *Session) batch(args []string, input io.Reader) (result object, failure error) {
	steps, keepGoing, err := parseBatch(args, input)
	display := append([]string{"batch"}, args...)
	if err == nil {
		display = []string{"batch"}
		if keepGoing {
			display = append(display, "--continue")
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
	batch := request{Op: "batch", Continue: keepGoing, Steps: make([]request, len(steps))}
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
