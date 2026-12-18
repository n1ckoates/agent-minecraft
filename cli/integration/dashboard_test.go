package integration

import (
	"net/http"
	"strings"
	"testing"
	"time"
)

func TestDashboardLifecycle(t *testing.T) {
	requireBinary(t)
	dir := t.TempDir()
	start := ok(t, dir, "dashboard", "start", "--port", "0")
	stopped := false
	defer func() {
		if !stopped {
			cli(t, dir, "dashboard", "stop")
		}
	}()
	addr, _ := start["url"].(string)
	if !strings.HasPrefix(addr, "http://127.0.0.1:") {
		t.Fatal(start)
	}
	client := http.Client{Timeout: 3 * time.Second}
	res, err := client.Get(addr)
	if err != nil {
		t.Fatal(err)
	}
	res.Body.Close()
	if res.StatusCode != http.StatusOK {
		t.Fatal(res.Status)
	}
	if cli(t, dir, "dashboard", "start", "--port", "0").code == 0 {
		t.Fatal("duplicate viewer")
	}
	ok(t, dir, "dashboard", "stop")
	stopped = true
	if cli(t, dir, "dashboard", "stop").code == 0 {
		t.Fatal("second stop succeeded")
	}
}
