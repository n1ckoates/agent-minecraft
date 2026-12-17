package session

import (
	"encoding/json"
	"net"
	"os"
	"path/filepath"
	"reflect"
	"strings"
	"testing"
)

func TestLaunch(t *testing.T) {
	for _, a := range [][]string{{"--player"}, {"--player", "--headed"}, {"--player", "Scout", "--player", "B"}, {"--other"}} {
		if _, e := parseLaunch(a); e == nil {
			t.Fatal(a)
		}
	}
	for _, a := range [][]string{nil, {"--foreground"}, {"--headed"}, {"--headed", "--foreground", "--player", "Scout"}} {
		opts, e := parseLaunch(a)
		s := strings.Join(a, " ")
		if e != nil || opts.foreground != strings.Contains(s, "--foreground") || opts.headed != strings.Contains(s, "--headed") || opts.player == "Scout" != strings.Contains(s, "Scout") {
			t.Fatal(a)
		}
	}
	if offlineUUID("Steve") != "5627dd98-e6be-3c21-b8a8-e92344183641" {
		t.Fatal("offline UUID")
	}
}
func TestBoundaries(t *testing.T) {
	for _, s := range []string{"localhost:0", "localhost:65536", "127.0.0.1:3/foo", "localhost.example", "localhost:", "192.168.1.1", "localhost@elsewhere.org"} {
		if _, e := port(s); e == nil {
			t.Fatal(s)
		}
	}
	for a, want := range map[string]string{"localhost": "25565", "localhost:65535": "65535", "127.0.0.1:1": "1"} {
		if got, e := port(a); e != nil || got != want {
			t.Fatal(a)
		}
	}
	for _, s := range []string{"..", "./name", "a/b", "", strings.Repeat("x", 25)} {
		if sessionName.MatchString(s) {
			t.Fatal(s)
		}
	}
	if !sessionName.MatchString("player-2_a") {
		t.Fatal("valid session")
	}
}
func TestBatch(t *testing.T) {
	a, b, e := parseBatch([]string{"--continue", "command /example start", "wait event chat first round", "wait ticks 15", "options gamma 0.5"}, nil)
	c, d, f := parseBatch([]string{"--continue"}, strings.NewReader(`[["command","example","start"],["wait","event","chat","first round"],["wait","ticks",15],["options","gamma",0.5]]`))
	if e != nil || f != nil || !b || !d || !reflect.DeepEqual(a, c) {
		t.Fatal(a, b, c, d, e, f)
	}
	for _, s := range []string{"[]", "[1]", `[["--bail"]]`, "[[]]", `[["close"]]`, `[["connect","localhost"]]`, `[["command",""]]`, `[["use","--capture","x.png","--ticks",1]]`, `[["snapshot"]] true`, `[["options","fov"]]`, `[["options","fov",90,"gamma"]]`} {
		if _, _, e := parseBatch(nil, strings.NewReader(s)); e == nil {
			t.Fatal(s)
		}
	}
}
func TestPrivateIPC(t *testing.T) {
	dir, err := os.MkdirTemp("/tmp", "am-test")
	if err != nil {
		t.Fatal(err)
	}
	defer os.RemoveAll(dir)
	s := open(dir, "test")
	if err = os.MkdirAll(s.dir, 0700); err != nil {
		t.Fatal(err)
	}
	l, err := net.Listen("unix", s.socket)
	if err != nil {
		t.Fatal(err)
	}
	defer l.Close()
	dst := filepath.Join(dir, "new folder", "first shot.png")
	os.WriteFile(filepath.Join(s.dir, "frame-2.png"), []byte("png"), 0600)
	go func() {
		c, err := l.Accept()
		if err != nil {
			return
		}
		defer c.Close()
		var r request
		if json.NewDecoder(c).Decode(&r) != nil || r.Op != "batch" || r.Continue || len(r.Steps) != 3 || r.Steps[0].Op != "screenshot" || r.Steps[0].Path != "" {
			t.Error("unexpected wire", r)
			return
		}
		c.Write([]byte(`{"ok":false,"results":[{"file":"frame-2.png"},{"error":"invalid slot"}]}`))
	}()
	reply, err := s.batch([]string{"screenshot " + dst, "slot 19", "snapshot"}, nil)
	data, _ := os.ReadFile(dst)
	if err != nil || reply["ok"] != false || string(data) != "png" {
		t.Fatal(reply, err)
	}
	if err = (step{dest: dst}).publish(s.dir, object{"file": "../other.png"}); err == nil {
		t.Fatal("unsafe file")
	}
}

func TestStartupDiagnostic(t *testing.T) {
	s := open(t.TempDir(), "test")
	if err := os.MkdirAll(s.dir, 0700); err != nil {
		t.Fatal(err)
	}
	const report = "AGENT_MINECRAFT_ACCESS: Minecraft test lacks 1 private member\nAGENT_MINECRAFT_ACCESS:   chat history\nAGENT_MINECRAFT_ACCESS:     field Chat.missing: not found\n"
	if err := os.WriteFile(s.log, []byte("other log text\n"+report+"crash report\n"+report), 0600); err != nil {
		t.Fatal(err)
	}
	got := s.startupError("exited").Error()
	if strings.Count(got, "Chat.missing") != 1 || !strings.Contains(got, "chat history") || !strings.Contains(got, s.log) || strings.Contains(got, "other log text") {
		t.Fatal(got)
	}
}
