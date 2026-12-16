// Command smoke drives the real agent-minecraft CLI through one disposable,
// hidden, foreground client session and reports what it observed.
//
//	cd cli && go run ./cmd/smoke [--server 127.0.0.1:PORT]
//
// Without --server it checks startup, the title screen, screenshots, events,
// recording and error diagnostics. With --server it also joins a trusted,
// offline, loopback-only server supplied by the caller and exercises play
// commands. It never starts or manages a server. Artifacts go to
// build/smoke/SESSION/ in this checkout.
package main

import (
	"bytes"
	"context"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"math"
	"os"
	"os/exec"
	"os/signal"
	"path/filepath"
	"regexp"
	"runtime"
	"slices"
	"strconv"
	"strings"
	"syscall"
	"time"
)

type object = map[string]any

const (
	pass = "pass"
	warn = "warn"
	fail = "fail"
	skip = "skip"
)

type check struct {
	Name    string  `json:"name"`
	Status  string  `json:"status"`
	Detail  string  `json:"detail,omitempty"`
	Seconds float64 `json:"seconds"`
}

// outcome lets a check finish with a status other than pass or fail.
type outcome struct{ status, detail string }

func (o outcome) Error() string { return o.detail }

func warnf(format string, a ...any) error { return outcome{warn, fmt.Sprintf(format, a...)} }
func skipf(format string, a ...any) error { return outcome{skip, fmt.Sprintf(format, a...)} }

type report struct {
	Session   string   `json:"session"`
	Player    string   `json:"player"`
	Server    string   `json:"server,omitempty"`
	CLI       string   `json:"cli"`
	FFmpeg    string   `json:"ffmpeg,omitempty"`
	Started   string   `json:"started"`
	Seconds   float64  `json:"seconds"`
	Result    string   `json:"result"`
	Notes     []string `json:"notes,omitempty"`
	Checks    []check  `json:"checks"`
	Artifacts []string `json:"artifacts"`
}

type runner struct {
	ctx                context.Context
	root, cli, out     string
	session, player    string
	server             string
	sessionDir, socket string
	env                []string
	rep                *report
	commands           *os.File
	launcher           *exec.Cmd
	launcherDone       chan struct{}
	launcherExit       error
	launcherErr        bytes.Buffer
	gamePID            int
	recording          bool
	failures           int
	createdSession     bool
}

func main() {
	os.Exit(run())
}

func run() int {
	server := flag.String("server", "", "trusted offline loopback server, 127.0.0.1:PORT or localhost:PORT")
	const timeout = 10 * time.Minute
	flag.Parse()
	if flag.NArg() != 0 {
		fmt.Fprintln(os.Stderr, "smoke: unexpected arguments:", flag.Args())
		return 2
	}
	if *server != "" && !regexp.MustCompile(`^(localhost|127\.0\.0\.1):[0-9]{1,5}$`).MatchString(*server) {
		fmt.Fprintln(os.Stderr, "smoke: --server must be 127.0.0.1:PORT or localhost:PORT (trusted loopback only)")
		return 2
	}

	root, err := checkout()
	if err != nil {
		fmt.Fprintln(os.Stderr, "smoke:", err)
		return 2
	}
	r := &runner{
		root: root, server: *server,
		session: "smoke-" + strconv.FormatInt(time.Now().UnixMilli(), 36),
		player:  "Smoke" + randomHex(3),
	}
	r.cli = filepath.Join(root, "agent-minecraft")
	r.out = filepath.Join(root, "build", "smoke", r.session)
	// Keep the same isolated checkout state even when a long worktree path
	// would overflow the macOS Unix socket limit.
	home := root
	if len(filepath.Join(root, ".sessions", r.session, "control.sock")) >= 104 {
		temp, err := os.MkdirTemp("/tmp", "am-smoke-")
		if err != nil {
			fmt.Fprintln(os.Stderr, err)
			return 1
		}
		defer os.RemoveAll(temp)
		home = filepath.Join(temp, "home")
		if err := os.Symlink(root, home); err != nil {
			fmt.Fprintln(os.Stderr, err)
			return 1
		}
	}
	r.sessionDir = filepath.Join(root, ".sessions", r.session)
	r.socket = filepath.Join(home, ".sessions", r.session, "control.sock")
	if err := os.MkdirAll(r.out, 0o755); err != nil {
		fmt.Fprintln(os.Stderr, "smoke:", err)
		return 2
	}
	r.commands, err = os.Create(filepath.Join(r.out, "commands.log"))
	if err != nil {
		fmt.Fprintln(os.Stderr, "smoke:", err)
		return 1
	}
	r.rep = &report{Session: r.session, Player: r.player, Server: r.server, CLI: r.cli,
		Started: time.Now().Format(time.RFC3339), Artifacts: []string{}}

	// The harness must use the same checkout and encoder as its CLI subprocesses.
	for _, kv := range os.Environ() {
		if strings.HasPrefix(kv, "AGENT_MINECRAFT_FFMPEG=") {
			if value := os.Getenv("AGENT_MINECRAFT_FFMPEG"); strings.TrimSpace(value) != "" {
				path, err := filepath.Abs(value)
				if err != nil {
					fmt.Fprintln(os.Stderr, "smoke:", err)
					return 1
				}
				r.env = append(r.env, "AGENT_MINECRAFT_FFMPEG="+path)
			}
			continue
		}
		if strings.HasPrefix(kv, "AGENT_MINECRAFT_HOME=") {
			r.rep.Notes = append(r.rep.Notes, "ignored "+strings.SplitN(kv, "=", 2)[0]+" to test built-in paths")
			continue
		}
		r.env = append(r.env, kv)
	}

	r.env = append(r.env, "AGENT_MINECRAFT_HOME="+home)
	start := time.Now()
	ctx, cancel := context.WithTimeout(context.Background(), timeout-cleanupBudget)
	defer cancel()
	ctx, stop := signal.NotifyContext(ctx, os.Interrupt, syscall.SIGTERM, syscall.SIGHUP)
	defer stop()
	r.ctx = ctx

	fmt.Printf("smoke: session %s, player %s, artifacts %s\n", r.session, r.player, r.out)
	r.scenario()
	if err := ctx.Err(); err != nil {
		reason := "timed out after " + (timeout - cleanupBudget).String()
		if !errors.Is(ctx.Err(), context.DeadlineExceeded) {
			reason = "interrupted"
		}
		r.record("scenario", time.Now(), errors.New(reason))
	}
	r.cleanup()

	r.rep.Seconds = round(time.Since(start).Seconds())
	r.rep.Result = pass
	for _, c := range r.rep.Checks {
		if c.Status == fail {
			r.rep.Result = fail
		}
	}
	if r.rep.Result == pass && r.createdSession {
		if err := os.RemoveAll(r.sessionDir); err != nil {
			r.rep.Notes = append(r.rep.Notes, "could not remove session directory: "+err.Error())
		}
	} else if r.createdSession {
		r.rep.Notes = append(r.rep.Notes, "session directory kept at "+r.sessionDir)
	}
	data, _ := json.MarshalIndent(r.rep, "", "  ")
	if err := os.WriteFile(filepath.Join(r.out, "report.json"), append(data, '\n'), 0o644); err != nil {
		fmt.Fprintln(os.Stderr, "smoke:", err)
		return 1
	}
	r.commands.Close()
	r.summary()
	if r.rep.Result != pass {
		return 1
	}
	return 0
}

const cleanupBudget = 90 * time.Second

func checkout() (string, error) {
	var candidates []string
	if _, file, _, ok := runtime.Caller(0); ok && filepath.IsAbs(file) {
		candidates = append(candidates, filepath.Join(filepath.Dir(file), "..", "..", ".."))
	}
	if wd, err := os.Getwd(); err == nil {
		candidates = append(candidates, filepath.Join(wd, ".."), wd)
	}
	for _, c := range candidates {
		if _, err := os.Stat(filepath.Join(c, "cli", "go.mod")); err == nil {
			return filepath.Abs(c)
		}
	}
	return "", errors.New("cannot find the agent-minecraft checkout, run from cli/")
}

func randomHex(n int) string {
	b := make([]byte, n)
	rand.Read(b)
	return hex.EncodeToString(b)
}

func round(v float64) float64 { return math.Round(v*100) / 100 }

// step runs one named check. A fatal failure returns false so the caller can
// stop the phase.
func (r *runner) step(name string, fn func() (string, error)) bool {
	if r.ctx.Err() != nil {
		return false
	}
	start := time.Now()
	detail, err := fn()
	if err == nil {
		r.add(check{name, pass, detail, round(time.Since(start).Seconds())})
		return true
	}
	return r.record(name, start, err)
}

func (r *runner) record(name string, start time.Time, err error) bool {
	c := check{Name: name, Status: fail, Detail: err.Error(), Seconds: round(time.Since(start).Seconds())}
	var o outcome
	if errors.As(err, &o) {
		c.Status = o.status
	}
	if c.Status == fail && r.ctx.Err() != nil && !strings.Contains(c.Detail, "timed out") && !strings.Contains(c.Detail, "interrupted") {
		c.Detail += " (" + r.ctx.Err().Error() + ")"
	}
	r.add(c)
	if c.Status == fail {
		r.diagnose(name)
	}
	return c.Status != fail
}

func (r *runner) add(c check) {
	r.rep.Checks = append(r.rep.Checks, c)
	line := strings.ToUpper(c.Status)
	if c.Detail != "" {
		line += "  " + oneLine(c.Detail, 160)
	}
	fmt.Printf("  %-30s %s\n", c.Name, line)
}

// diagnose saves state for the first few failures while the client is alive.
func (r *runner) diagnose(name string) {
	r.failures++
	if r.failures > 3 || r.gamePID == 0 || !r.alive() {
		return
	}
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	base := filepath.Join(r.out, fmt.Sprintf("failure-%d-%s", r.failures, slug(name)))
	if res := r.exec(ctx, 15*time.Second, "", "snapshot"); res.code == 0 {
		os.WriteFile(base+"-snapshot.json", res.stdout, 0o644)
		r.artifact(base + "-snapshot.json")
	}
	if res := r.exec(ctx, 15*time.Second, "", "screenshot", base+".png"); res.code == 0 {
		r.artifact(base + ".png")
	}
}

func slug(s string) string {
	return strings.Trim(regexp.MustCompile(`[^a-z0-9]+`).ReplaceAllString(strings.ToLower(s), "-"), "-")
}

func oneLine(s string, n int) string {
	s = strings.Join(strings.Fields(s), " ")
	if len(s) > n {
		return s[:n] + "…"
	}
	return s
}

func (r *runner) artifact(path string) {
	if rel, err := filepath.Rel(r.root, path); err == nil && !strings.HasPrefix(rel, "..") {
		path = rel
	}
	if !slices.Contains(r.rep.Artifacts, path) {
		r.rep.Artifacts = append(r.rep.Artifacts, path)
	}
}

func (r *runner) summary() {
	counts := map[string]int{}
	for _, c := range r.rep.Checks {
		counts[c.Status]++
	}
	fmt.Printf("smoke: %s in %.0fs: %d pass, %d warn, %d skip, %d fail\n", strings.ToUpper(r.rep.Result),
		r.rep.Seconds, counts[pass], counts[warn], counts[skip], counts[fail])
	for _, c := range r.rep.Checks {
		if c.Status == fail {
			fmt.Printf("  FAIL %s: %s\n", c.Name, oneLine(c.Detail, 400))
		}
	}
	for _, n := range r.rep.Notes {
		fmt.Println("  note:", n)
	}
	fmt.Println("  report:", filepath.Join(r.out, "report.json"))
	if r.rep.Result != pass {
		fmt.Println("  client log:", filepath.Join(r.out, "client.log"))
	}
}
