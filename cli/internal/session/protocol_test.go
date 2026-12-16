package session

import (
	"bufio"
	"encoding/json"
	"net"
	"os"
	"path/filepath"
	"reflect"
	"strconv"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

// The Java tests read the same cases, so both sides agree on each request and
// on its positional form for released clients.
func TestProtocolCases(t *testing.T) {
	data, err := os.ReadFile("../../../java/mod/src/test/resources/protocol-cases.json")
	if err != nil {
		t.Fatal(err)
	}
	var cases []struct {
		CLI     []string        `json:"cli"`
		Request json.RawMessage `json:"request"`
		Legacy  []string        `json:"legacy"`
	}
	if err := json.Unmarshal(data, &cases); err != nil {
		t.Fatal(err)
	}
	t.Chdir(t.TempDir())
	for _, c := range cases {
		var want request
		if err := json.Unmarshal(c.Request, &want); err != nil {
			t.Fatal(err)
		}
		if got := want.legacy(); !reflect.DeepEqual(got, c.Legacy) {
			t.Errorf("%s: legacy %q, want %q", c.Request, got, c.Legacy)
		}
		if c.CLI == nil {
			continue
		}
		var got request
		if c.CLI[0] == "batch" {
			steps, bail, err := parseBatch(c.CLI[1:], nil)
			if err != nil {
				t.Fatal(c.CLI, err)
			}
			got = request{Op: "batch", Bail: bail}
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

func writeMarker(t *testing.T, s *Session, launched, advertised int) {
	t.Helper()
	os.WriteFile(filepath.Join(s.dir, "pid"), []byte(strconv.Itoa(launched)), 0600)
	marker := `{"protocol":2,"pid":` + strconv.Itoa(advertised) + `}`
	if err := os.WriteFile(filepath.Join(s.dir, protocolMarker), []byte(marker), 0600); err != nil {
		t.Fatal(err)
	}
}

func TestRequestFormatFollowsTheClientMarker(t *testing.T) {
	slot := request{Op: "slot", Slot: "3"}
	for _, c := range []struct {
		name             string
		launched, marker int
		want             string
	}{
		{"released client without marker", 0, 0, `["slot","3"]`},
		{"marker from an earlier process", 4242, 4243, `["slot","3"]`},
		{"current client", 4242, 4242, `{"v":2,"op":"slot","slot":"3"}`},
	} {
		t.Run(c.name, func(t *testing.T) {
			s := testSession(t)
			lines, _ := fakeClient(t, s, `{"ok":true,"tick":5}`)
			if c.launched != 0 {
				writeMarker(t, s, c.launched, c.marker)
			}
			reply, err := s.request(slot)
			if err != nil || reply["ok"] != true {
				t.Fatal(reply, err)
			}
			if got := <-lines; got != c.want {
				t.Errorf("sent %s, want %s", got, c.want)
			}
		})
	}
}

func TestStructuredBatchReachesCurrentClients(t *testing.T) {
	s := testSession(t)
	lines, _ := fakeClient(t, s, `{"ok":false,"results":[{"ok":true,"tick":1},{"tick":1,"error":"java.lang.IllegalArgumentException: Expected 1 to 9"}]}`)
	writeMarker(t, s, 77, 77)
	reply, err := s.batch([]string{"wait chat hello there --new", "slot 10"}, nil)
	if err != nil || reply["ok"] != false {
		t.Fatal(reply, err)
	}
	var sent request
	if err := json.Unmarshal([]byte(<-lines), &sent); err != nil {
		t.Fatal(err)
	}
	want := request{V: 2, Op: "batch", Steps: []request{
		{Op: "wait", Condition: "chat", Value: "hello there", New: true},
		{Op: "slot", Slot: "10"},
	}}
	if !reflect.DeepEqual(sent, want) {
		t.Errorf("sent %+v", sent)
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
// exchange must not be repeated in either format.
func TestFailedRepliesAreNotRetried(t *testing.T) {
	for _, current := range []bool{false, true} {
		s := testSession(t)
		lines, accepted := fakeClient(t, s, "")
		if current {
			writeMarker(t, s, 9, 9)
		}
		_, err := s.request(request{Op: "use"})
		if err == nil || !strings.Contains(err.Error(), "client reply failed") {
			t.Fatal(err)
		}
		<-lines
		time.Sleep(200 * time.Millisecond)
		if n := accepted.Load(); n != 1 {
			t.Fatalf("current=%v: %d connections", current, n)
		}
	}
}
