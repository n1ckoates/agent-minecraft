package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"math"
	"os/exec"
	"strconv"
	"strings"
	"time"
)

type result struct {
	stdout, stderr []byte
	code           int
	err            error
}

// message returns the CLI's JSON error, or the raw stderr.
func (res result) message() string {
	var e struct{ Error string }
	if json.Unmarshal(res.stderr, &e) == nil && e.Error != "" {
		return e.Error
	}
	if s := strings.TrimSpace(string(res.stderr)); s != "" {
		return s
	}
	if res.err != nil {
		return res.err.Error()
	}
	return fmt.Sprintf("exit %d", res.code)
}

func (r *runner) exec(ctx context.Context, limit time.Duration, stdin string, args ...string) result {
	return r.execAs(ctx, limit, stdin, append([]string{"--session", r.session}, args...)...)
}

func (r *runner) execAs(ctx context.Context, limit time.Duration, stdin string, args ...string) result {
	ctx, cancel := context.WithTimeout(ctx, limit)
	defer cancel()
	cmd := exec.CommandContext(ctx, r.cli, args...)
	cmd.Env = r.env
	cmd.Dir = r.out
	cmd.WaitDelay = 5 * time.Second
	if stdin != "" {
		cmd.Stdin = strings.NewReader(stdin)
	}
	var stdout, stderr bytes.Buffer
	cmd.Stdout, cmd.Stderr = &stdout, &stderr
	start := time.Now()
	err := cmd.Run()
	res := result{stdout: stdout.Bytes(), stderr: stderr.Bytes(), err: err}
	if cmd.ProcessState != nil {
		res.code = cmd.ProcessState.ExitCode()
	}
	if ctx.Err() != nil {
		res.code = -1
		res.err = fmt.Errorf("%s timed out after %s", strings.Join(args, " "), time.Since(start).Round(time.Second))
		if errors.Is(r.ctx.Err(), context.Canceled) {
			res.err = errors.New("interrupted")
		}
	}
	if r.commands != nil {
		fmt.Fprintf(r.commands, "$ agent-minecraft %s  # exit %d in %.2fs\n", shellQuote(args), res.code, time.Since(start).Seconds())
		if stdin != "" {
			fmt.Fprintf(r.commands, "stdin: %s\n", stdin)
		}
		if len(res.stdout) > 0 {
			fmt.Fprintf(r.commands, "stdout: %s\n", truncate(res.stdout, 4000))
		}
		if len(res.stderr) > 0 {
			fmt.Fprintf(r.commands, "stderr: %s\n", truncate(res.stderr, 4000))
		}
	}
	return res
}

func shellQuote(args []string) string {
	out := make([]string, len(args))
	for i, a := range args {
		if a == "" || strings.ContainsAny(a, " '\"$\\*?[]{}()<>|&;#~") {
			a = "'" + strings.ReplaceAll(a, "'", `'\''`) + "'"
		}
		out[i] = a
	}
	return strings.Join(out, " ")
}

func truncate(b []byte, n int) string {
	s := strings.TrimSpace(string(b))
	if len(s) > n {
		return s[:n] + "…"
	}
	return s
}

// call runs one command that must succeed and print a JSON object.
func (r *runner) call(args ...string) (object, error) {
	res := r.exec(r.ctx, 150*time.Second, "", args...)
	if res.err != nil && res.code == -1 {
		return nil, res.err
	}
	if res.code != 0 {
		return nil, fmt.Errorf("%s: exit %d: %s", strings.Join(args, " "), res.code, res.message())
	}
	var o object
	if err := json.Unmarshal(res.stdout, &o); err != nil {
		return nil, fmt.Errorf("%s: invalid JSON on stdout: %v: %s", strings.Join(args, " "), err, truncate(res.stdout, 200))
	}
	return o, nil
}

// batch runs in-game steps, stopping at the first failure, and returns each row.
func (r *runner) batch(steps ...[]string) ([]object, error) {
	wire, _ := json.Marshal(steps)
	res := r.exec(r.ctx, 150*time.Second, string(wire), "batch")
	if res.err != nil && res.code == -1 {
		return nil, res.err
	}
	var rows []object
	if err := json.Unmarshal(res.stdout, &rows); err != nil {
		return nil, fmt.Errorf("batch: exit %d: %s", res.code, res.message())
	}
	for i, row := range rows {
		if e, ok := row["error"]; ok {
			return rows, fmt.Errorf("batch step %d (%s): %v", i+1, strings.Join(steps[i], " "), e)
		}
	}
	if res.code != 0 {
		return rows, fmt.Errorf("batch: exit %d: %s", res.code, res.message())
	}
	if len(rows) != len(steps) {
		return rows, fmt.Errorf("batch returned %d of %d rows", len(rows), len(steps))
	}
	return rows, nil
}

// waitState waits for a condition and snapshots the same tick. Waits only
// return the tick, cursor and matched fact.
func (r *runner) waitState(condition ...string) (object, error) {
	rows, err := r.batch(append([]string{"wait"}, condition...), []string{"snapshot"})
	if err != nil {
		return nil, err
	}
	if _, ok := num(rows[0], "cursor"); !ok || rows[0]["ok"] != true {
		return nil, fmt.Errorf("wait %s replied %s", strings.Join(condition, " "), truncate(mustJSON(rows[0]), 200))
	}
	return rows[1], nil
}

// refuse runs a command that must fail with a JSON error containing want.
func (r *runner) refuse(args []string, want ...string) (string, error) {
	res := r.execAs(r.ctx, 60*time.Second, "", args...)
	if res.code == -1 {
		return "", res.err
	}
	if res.code == 0 {
		return "", fmt.Errorf("%s succeeded, expected an error", strings.Join(args, " "))
	}
	var e struct{ Error string }
	if err := json.Unmarshal(res.stderr, &e); err != nil || e.Error == "" {
		return "", fmt.Errorf("expected a JSON error on stderr, got %q", truncate(res.stderr, 200))
	}
	for _, w := range want {
		if !strings.Contains(e.Error, w) {
			return "", fmt.Errorf("error %q lacks %q", e.Error, w)
		}
	}
	return e.Error, nil
}

func (r *runner) own(args ...string) []string {
	return append([]string{"--session", r.session}, args...)
}

func get(v any, path ...string) any {
	for _, p := range path {
		o, ok := v.(object)
		if !ok {
			return nil
		}
		v = o[p]
	}
	return v
}

func str(v any, path ...string) string { s, _ := get(v, path...).(string); return s }

func num(v any, path ...string) (float64, bool) { n, ok := get(v, path...).(float64); return n, ok }

func objects(v any, path ...string) []object {
	var out []object
	list, _ := get(v, path...).([]any)
	for _, x := range list {
		if o, ok := x.(object); ok {
			out = append(out, o)
		}
	}
	return out
}

func stringList(v any, path ...string) []string {
	var out []string
	list, _ := get(v, path...).([]any)
	for _, x := range list {
		if s, ok := x.(string); ok {
			out = append(out, s)
		}
	}
	return out
}

type vec struct{ x, y, z float64 }

func position(v any, path ...string) (vec, bool) {
	p := get(v, path...)
	x, ok1 := num(p, "x")
	y, ok2 := num(p, "y")
	z, ok3 := num(p, "z")
	return vec{x, y, z}, ok1 && ok2 && ok3
}

func (a vec) String() string { return fmt.Sprintf("%.2f %.2f %.2f", a.x, a.y, a.z) }

func horizontal(a, b vec) float64 { return math.Hypot(a.x-b.x, a.z-b.z) }

func cursor(o object) (string, error) {
	c, ok := num(o, "cursor")
	if !ok || c < 0 {
		return "", errors.New("snapshot has no event cursor")
	}
	return strconv.FormatInt(int64(c), 10), nil
}

func fmtNum(v float64) string { return strconv.FormatFloat(v, 'f', -1, 64) }
