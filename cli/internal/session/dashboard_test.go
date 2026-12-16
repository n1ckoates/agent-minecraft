package session

import (
	"encoding/json"
	"net"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"testing"
)

func TestDashboard(t *testing.T) {
	s := testSession(t)
	d := &dashboard{root: s.root}
	const host = "127.0.0.1:4849"
	h := d.handler(host)
	fetch := func(path, origin, tag string, api bool) *httptest.ResponseRecorder {
		req := httptest.NewRequest(http.MethodGet, "http://"+origin+path, nil)
		if api {
			req.Header.Set("X-Agent-Minecraft", "dashboard")
		}
		req.Header.Set("If-None-Match", tag)
		w := httptest.NewRecorder()
		h.ServeHTTP(w, req)
		return w
	}
	for _, path := range []string{"/", "/style.css", "/app.js", "/cube.svg"} {
		if got := fetch(path, host, "", false); got.Code != http.StatusOK || got.Body.Len() == 0 {
			t.Errorf("%s: %d", path, got.Code)
		}
	}
	for _, path := range []string{"/activity", "/sessions", "/frame/test"} {
		if fetch(path, "example.com", "", true).Code != http.StatusForbidden || fetch(path, host, "", false).Code != http.StatusForbidden {
			t.Fatal(path)
		}
	}
	l, err := net.Listen("unix", filepath.Join(s.root, "dashboard.sock"))
	if err != nil {
		t.Fatal(err)
	}
	defer l.Close()
	fakeClient(t, s, `{"ok":false,"results":[{"error":"oops"}]}`)
	_, err = s.batch(nil, strings.NewReader(`[["slot",22]]`))
	if err != nil {
		t.Fatal(err)
	}
	conn, err := l.Accept()
	if err != nil {
		t.Fatal(err)
	}
	d.receive(conn)
	got := fetch("/activity", host, "", true)
	var rows []entry
	if err = json.Unmarshal(got.Body.Bytes(), &rows); err != nil || len(rows) != 1 || rows[0].Status != "error" || rows[0].Session != "test" || !strings.Contains(rows[0].Command, "slot 22") || rows[0].Output != `[{"error":"oops"}]` {
		t.Fatal(got.Body.String(), err)
	}
	if fetch("/activity", host, got.Header().Get("ETag"), true).Code != http.StatusNotModified {
		t.Fatal("unchanged feed resent")
	}
}
