// Package integration runs the installed agent-minecraft executable against an
// authored fixture pack. It is opt-in: set AGENT_MINECRAFT_BIN to the absolute
// path of the binary, for example build/install/agent-minecraft/bin/agent-minecraft.
// Without it every test and benchmark skips, so ordinary go test stays offline.
//
// The tests need only the pinned Minecraft client, which the CLI installs
// into MINECRAFT_HOME (or the launcher cache) on first use. No client, server
// or GPU is started.
package integration

import (
	"bytes"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"
)

const binEnv = "AGENT_MINECRAFT_BIN"

var update = flag.Bool("update", false, "rewrite testdata/golden from the current output")

var (
	binary string // absolute path of the CLI under test
	state  string // private AGENT_MINECRAFT_HOME shared by all runs
)

func TestMain(m *testing.M) {
	flag.Parse()
	binary = os.Getenv(binEnv)
	if binary == "" {
		os.Exit(m.Run()) // Every test skips through requireBinary.
	}
	if !filepath.IsAbs(binary) {
		fmt.Fprintf(os.Stderr, "%s must be an absolute path, got %q\n", binEnv, binary)
		os.Exit(2)
	}
	if info, err := os.Stat(binary); err != nil || info.IsDir() || info.Mode()&0o111 == 0 {
		fmt.Fprintf(os.Stderr, "%s=%s is not an executable file\n", binEnv, binary)
		os.Exit(2)
	}
	dir, err := os.MkdirTemp("", "agent-minecraft-integration-")
	if err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(2)
	}
	state = dir
	code := m.Run()
	os.RemoveAll(dir)
	os.Exit(code)
}

func requireBinary(tb testing.TB) {
	tb.Helper()
	if binary == "" {
		tb.Skipf("set %s to the absolute path of an installed agent-minecraft to run integration tests", binEnv)
	}
}

// workspace returns a fresh directory outside the checkout holding the
// fixture pack at pack/ and the fixture world at world.tsv.
func workspace(tb testing.TB) string {
	tb.Helper()
	requireBinary(tb)
	dir, err := filepath.EvalSymlinks(tb.TempDir())
	if err != nil {
		tb.Fatal(err)
	}
	if err := writePack(filepath.Join(dir, "pack")); err != nil {
		tb.Fatal(err)
	}
	if err := writeFile(filepath.Join(dir, "world.tsv"), []byte(worldTSV())); err != nil {
		tb.Fatal(err)
	}
	return dir
}

type result struct {
	args   []string
	code   int
	stdout []byte
	stderr []byte
}

func (r result) String() string {
	return fmt.Sprintf("agent-minecraft %s\nexit %d\nstdout: %s\nstderr: %s",
		strings.Join(r.args, " "), r.code, r.stdout, r.stderr)
}

// cli runs the binary in dir with a private tool state directory.
func cli(tb testing.TB, dir string, args ...string) result {
	tb.Helper()
	cmd := exec.Command(binary, args...)
	cmd.Dir = dir
	// All fixtures use native commands. Make an accidental JVM launch fail.
	cmd.Env = append(os.Environ(), "AGENT_MINECRAFT_HOME="+state, "PATH="+filepath.Join(state, "no-java"))
	var stdout, stderr bytes.Buffer
	cmd.Stdout, cmd.Stderr = &stdout, &stderr
	err := cmd.Run()
	r := result{args: args, stdout: stdout.Bytes(), stderr: stderr.Bytes()}
	var exit *exec.ExitError
	switch {
	case errors.As(err, &exit):
		r.code = exit.ExitCode()
	case err != nil:
		tb.Fatalf("run %v: %v", args, err)
	}
	return r
}

// ok runs a command that must succeed with one JSON object on stdout.
func ok(tb testing.TB, dir string, args ...string) map[string]any {
	tb.Helper()
	r := cli(tb, dir, args...)
	if r.code != 0 {
		tb.Fatalf("expected success\n%s", r)
	}
	return object(tb, r, r.stdout)
}

// fail runs a command that must exit 1 with nothing on stdout and a JSON
// error as the last line of stderr. It returns the error message.
func fail(tb testing.TB, dir string, args ...string) string {
	tb.Helper()
	r := cli(tb, dir, args...)
	if r.code != 1 || len(r.stdout) != 0 {
		tb.Fatalf("expected exit 1 and empty stdout\n%s", r)
	}
	lines := strings.Split(strings.TrimSpace(string(r.stderr)), "\n")
	// Multi-line messages are JSON escaped, so the error is a single line.
	msg, _ := object(tb, r, []byte(lines[len(lines)-1]))["error"].(string)
	if msg == "" {
		tb.Fatalf("expected a JSON error on stderr\n%s", r)
	}
	return msg
}

func object(tb testing.TB, r result, data []byte) map[string]any {
	tb.Helper()
	if bytes.Count(bytes.TrimSpace(data), []byte("\n")) != 0 {
		tb.Fatalf("expected one line of JSON\n%s", r)
	}
	var v map[string]any
	if err := json.Unmarshal(data, &v); err != nil {
		tb.Fatalf("invalid JSON: %v\n%s", err, r)
	}
	return v
}

// expect compares selected JSON fields, normalising numbers to float64.
func expect(tb testing.TB, got map[string]any, want map[string]any) {
	tb.Helper()
	for k, w := range want {
		wj, _ := json.Marshal(w)
		gj, _ := json.Marshal(got[k])
		if !bytes.Equal(wj, gj) {
			tb.Errorf("%s = %s, want %s", k, gj, wj)
		}
	}
}

func keys(m map[string]any) []string {
	out := make([]string, 0, len(m))
	for k := range m {
		out = append(out, k)
	}
	return out
}

// files lists every regular file below dir, relative and slash separated.
func files(tb testing.TB, dir string) []string {
	tb.Helper()
	var out []string
	err := filepath.WalkDir(dir, func(path string, d os.DirEntry, err error) error {
		if err == nil && !d.IsDir() {
			rel, _ := filepath.Rel(dir, path)
			out = append(out, filepath.ToSlash(rel))
		}
		return err
	})
	if err != nil {
		tb.Fatal(err)
	}
	return out
}
