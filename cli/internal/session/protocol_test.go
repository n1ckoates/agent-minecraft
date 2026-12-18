package session

import (
	"bufio"
	"encoding/json"
	"net"
	"os"
	"path/filepath"
	"reflect"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

// The Java tests read the same cases, so both sides agree on each request.
func TestProtocolCases(t *testing.T) {
	data, err := os.ReadFile("../../../java/mod/src/test/resources/protocol-cases.json")
	if err != nil {
		t.Fatal(err)
	}
	var cases []struct {
		CLI     []string        `json:"cli"`
		Request json.RawMessage `json:"request"`
	}
	if err := json.Unmarshal(data, &cases); err != nil {
		t.Fatal(err)
	}
	t.Chdir(t.TempDir())
	for _, c := range cases {
		if c.CLI == nil {
			continue
		}
		var got request
		if c.CLI[0] == "batch" {
			steps, keepGoing, err := parseBatch(c.CLI[1:], nil)
			if err != nil {
				t.Fatal(c.CLI, err)
			}
			got = request{Op: "batch", Continue: keepGoing}
			for _, st := range steps {
				got.Steps = append(got.Steps, st.req)
			}
		} else {
			st, err := parseStep(c.CLI)
			if err != nil {
				t.Fatal(c.CLI, err)
			}
			got = st.req
		}
		// Compare the wire JSON, so a field the fixture omits must be empty.
		var gotJSON, wantJSON any
		encoded, _ := json.Marshal(got)
		json.Unmarshal(encoded, &gotJSON)
		json.Unmarshal(c.Request, &wantJSON)
		if !reflect.DeepEqual(gotJSON, wantJSON) {
			t.Errorf("%q: sent %s, want %s", c.CLI, encoded, c.Request)
		}
	}
}

// fakeClient accepts connections on the session socket and answers each
// request line with reply. It records every line it reads.
func fakeClient(t *testing.T, s *Session, reply string) (lines chan string, accepted *atomic.Int32) {
	t.Helper()
	if err := os.MkdirAll(s.dir, 0700); err != nil {
		t.Fatal(err)
	}
	l, err := net.Listen("unix", s.socket)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { l.Close() })
	lines, accepted = make(chan string, 8), new(atomic.Int32)
	go func() {
		for {
			c, err := l.Accept()
			if err != nil {
				return
			}
			accepted.Add(1)
			line, _ := bufio.NewReader(c).ReadString('\n')
			lines <- strings.TrimSpace(line)
			if reply != "" {
				c.Write([]byte(reply + "\n"))
			}
			c.Close()
		}
	}()
	return lines, accepted
}

func testSession(t *testing.T) *Session {
	dir, err := os.MkdirTemp("/tmp", "am-test")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { os.RemoveAll(dir) })
	return New(dir, "test", nil, nil)
}

func TestRequestsAreTyped(t *testing.T) {
	s := testSession(t)
	lines, _ := fakeClient(t, s, `{"ok":true,"tick":5}`)
	reply, err := s.request(request{Op: "slot", Slot: "3"})
	if err != nil || reply["ok"] != true {
		t.Fatal(reply, err)
	}
	if got, want := <-lines, `{"v":3,"op":"slot","slot":"3"}`; got != want {
		t.Errorf("sent %s, want %s", got, want)
	}
	entries, err := os.ReadDir(s.dir)
	if err != nil || len(entries) != 1 || entries[0].Name() != filepath.Base(s.socket) {
		t.Errorf("session files %v, %v", entries, err)
	}
}

func TestStructuredBatchReachesTheClient(t *testing.T) {
	s := testSession(t)
	lines, _ := fakeClient(t, s, `{"ok":false,"results":[{"ok":true,"tick":1},{"tick":1,"error":"java.lang.IllegalArgumentException: Expected 1 to 9"}]}`)
	reply, err := s.batch([]string{"wait event chat hello there", "slot 10"}, nil)
	if err != nil || reply["ok"] != false {
		t.Fatal(reply, err)
	}
	var sent request
	if err := json.Unmarshal([]byte(<-lines), &sent); err != nil {
		t.Fatal(err)
	}
	want := request{V: 3, Op: "batch", Steps: []request{
		{Op: "wait", Condition: "event", Type: "chat", Value: "hello there"},
		{Op: "slot", Slot: "10"},
	}}
	if !reflect.DeepEqual(sent, want) {
		t.Errorf("sent %+v", sent)
	}
}

func TestWaitSyntax(t *testing.T) {
	for _, bad := range [][]string{
		{"wait", "ticks", "5", "--timeout", "10"},
		{"wait", "ready", "--gone"},
		{"wait", "frame", "1"},
		{"wait", "grounded", "--timeout"},
		{"wait", "screen", "A", "--gone", "--gone"},
		{"wait", "screen", "A", "--timeout", "1", "--timeout", "2"},
		{"wait", "item", "--gone"},
		{"wait", "position", "1", "2", "3", "--since", "4"},
		{"wait", "event"},
		{"wait", "event", "chat"},
		{"wait", "event", "chat", " "},
		{"wait", "event", "sound"},
		{"wait", "event", "sound", "a", "b"},
		{"wait", "event", "entity_add", "minecraft:pig"},
		{"wait", "chat", "hello"},
		{"wait", "sound", "minecraft:x"},
		{"wait", "event", "chat", "hi", "--new"},
	} {
		if _, err := parseStep(bad); err == nil {
			t.Errorf("%q parsed", bad)
		}
	}
}

func TestClientErrorsKeepTheirMessage(t *testing.T) {
	s := testSession(t)
	fakeClient(t, s, `{"tick":3,"error":"java.lang.IllegalStateException: Not in play. Check snapshot or wait ready."}`)
	_, err := s.request(request{Op: "use"})
	if err == nil || err.Error() != "java.lang.IllegalStateException: Not in play. Check snapshot or wait ready." {
		t.Fatal(err)
	}
}

// The client may have acted before the connection broke, so a failed
// exchange must not be repeated.
func TestFailedRepliesAreNotRetried(t *testing.T) {
	s := testSession(t)
	lines, accepted := fakeClient(t, s, "")
	_, err := s.request(request{Op: "use"})
	if err == nil || !strings.Contains(err.Error(), "client reply failed") {
		t.Fatal(err)
	}
	<-lines
	time.Sleep(200 * time.Millisecond)
	if n := accepted.Load(); n != 1 {
		t.Fatalf("%d connections", n)
	}
}
