package session

import (
	"embed"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"
)

//go:embed dashboard/*
var assets embed.FS

type entry struct {
	ID      int    `json:"id"`
	Session string `json:"session"`
	Command string `json:"command"`
	Started int64  `json:"started"`
	Status  string `json:"status"`
	Output  string `json:"output,omitempty"`
}

// Activity is best-effort. A stopped or overloaded viewer must never prevent a command.
func (s *Session) observe(args []string) func(object, error) {
	conn, err := net.DialTimeout("unix", filepath.Join(s.root, "dashboard.sock"), 20*time.Millisecond)
	if err != nil {
		return func(object, error) {}
	}
	send := func(e entry) {
		conn.SetWriteDeadline(time.Now().Add(50 * time.Millisecond))
		_ = json.NewEncoder(conn).Encode(e)
	}
	send(entry{Session: filepath.Base(s.dir), Command: strings.Join(args, " ")})
	return func(result object, err error) {
		defer conn.Close()
		e := entry{Status: "ok"}
		var output any = result
		if rows, ok := result["results"]; ok {
			output = rows
			if result["ok"] != true {
				e.Status = "error"
			}
		}
		if err != nil {
			e.Status = "error"
			output = object{"error": err.Error()}
		}
		data, _ := json.Marshal(output)
		if len(data) > 128<<10 {
			e.Output = string(data[:128<<10]) + "… (truncated)"
		} else {
			e.Output = string(data)
		}
		send(e)
	}
}

type dashboard struct {
	root     string
	stop     chan net.Conn
	mu       sync.Mutex
	revision int
	entries  []*entry
}

func (d *dashboard) receive(c net.Conn) {
	c.SetReadDeadline(time.Now().Add(3 * time.Second))
	in := json.NewDecoder(io.LimitReader(c, 1<<20))
	var e entry
	if in.Decode(&e) != nil {
		c.Close()
		return
	}
	if e.Session == "" && e.Command == "stop" {
		select {
		case d.stop <- c:
		default:
			c.Close()
		}
		return
	}
	defer c.Close()
	if !ValidName(e.Session) {
		return
	}
	d.mu.Lock()
	d.revision++
	e.ID, e.Started, e.Status, e.Output = d.revision, time.Now().UnixMilli(), "running", ""
	if len(d.entries) >= 100 {
		d.entries = d.entries[1:]
	}
	d.entries = append(d.entries, &e)
	d.mu.Unlock()
	c.SetReadDeadline(time.Now().Add(5 * time.Minute))
	var end entry
	if in.Decode(&end) != nil {
		end.Status = "interrupted"
	}
	d.mu.Lock()
	e.Status, e.Output = end.Status, end.Output
	d.revision++
	d.mu.Unlock()
}

func (d *dashboard) handler(host string) http.Handler {
	mux := http.NewServeMux()
	for _, file := range []string{"index.html", "style.css", "app.js", "cube.svg"} {
		route := "/" + file
		if file == "index.html" {
			route = "/{$}"
		}
		mux.HandleFunc("GET "+route, func(w http.ResponseWriter, r *http.Request) { http.ServeFileFS(w, r, assets, "dashboard/"+file) })
	}
	mux.HandleFunc("GET /sessions", func(w http.ResponseWriter, _ *http.Request) {
		result, err := listSessions(d.root)
		if err != nil {
			http.Error(w, "Sessions unavailable", http.StatusInternalServerError)
			return
		}
		w.Header().Set("Content-Type", "application/json")
		json.NewEncoder(w).Encode(result)
	})
	mux.HandleFunc("GET /activity", func(w http.ResponseWriter, r *http.Request) {
		d.mu.Lock()
		tag := fmt.Sprintf(`"%d"`, d.revision)
		if r.Header.Get("If-None-Match") == tag {
			d.mu.Unlock()
			w.WriteHeader(http.StatusNotModified)
			return
		}
		data, _ := json.Marshal(d.entries)
		d.mu.Unlock()
		w.Header().Set("ETag", tag)
		w.Header().Set("Content-Type", "application/json")
		w.Write(data)
	})
	mux.HandleFunc("GET /frame/{name}", func(w http.ResponseWriter, r *http.Request) {
		name := r.PathValue("name")
		if !ValidName(name) {
			http.NotFound(w, r)
			return
		}
		c, err := net.DialTimeout("unix", filepath.Join(d.root, ".sessions", name, "view.sock"), time.Second)
		if err != nil {
			http.Error(w, "Waiting for client", http.StatusServiceUnavailable)
			return
		}
		defer c.Close()
		c.SetReadDeadline(time.Now().Add(4 * time.Second))
		w.Header().Set("Content-Type", "image/jpeg")
		io.Copy(w, io.LimitReader(c, 8<<20))
	})
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Security-Policy", "default-src 'self'; img-src 'self' blob:; frame-ancestors 'none'; base-uri 'none'")
		w.Header().Set("Cache-Control", "no-store")
		w.Header().Set("Cross-Origin-Resource-Policy", "same-origin")
		w.Header().Set("X-Content-Type-Options", "nosniff")
		if r.Host != host || (r.Header.Get("Sec-Fetch-Site") == "cross-site") || (r.URL.Path == "/sessions" || r.URL.Path == "/activity" || strings.HasPrefix(r.URL.Path, "/frame/")) && r.Header.Get("X-Agent-Minecraft") != "dashboard" {
			http.Error(w, "Local dashboard only", http.StatusForbidden)
			return
		}
		mux.ServeHTTP(w, r)
	})
}

// Dashboard starts a detached viewer, reporting success only after both listeners bind.
// Stop uses the private socket. Nothing on HTTP can control a process.
func Dashboard(root string, args []string) (object, error) {
	if len(args) == 1 && args[0] == "stop" {
		conn, err := net.DialTimeout("unix", filepath.Join(root, "dashboard.sock"), time.Second)
		if err != nil {
			return nil, errors.New("dashboard is not running")
		}
		defer conn.Close()
		conn.SetDeadline(time.Now().Add(3 * time.Second))
		if err = json.NewEncoder(conn).Encode(entry{Command: "stop"}); err != nil {
			return nil, err
		}
		var reply object
		err = json.NewDecoder(conn).Decode(&reply)
		return reply, err
	}
	port := 4849
	if len(args) == 3 && args[1] == "--port" {
		n, err := strconv.Atoi(args[2])
		if err != nil || n < 0 || n > 65535 {
			return nil, errors.New("expected port 0–65535")
		}
		port = n
		args = args[:1]
	}
	if len(args) != 1 || args[0] != "start" {
		return nil, errors.New("usage: dashboard start [--port PORT] | stop")
	}
	if os.Getenv("_AGENT_MINECRAFT_VIEWER") == "1" {
		return nil, serveDashboard(root, port)
	}
	exe, err := os.Executable()
	if err != nil {
		return nil, err
	}
	cmd := exec.Command(exe, "dashboard", "start", "--port", strconv.Itoa(port))
	cmd.Env = append(os.Environ(), "_AGENT_MINECRAFT_VIEWER=1")
	cmd.SysProcAttr = &syscall.SysProcAttr{Setsid: true}
	cmd.Dir = "/"
	ready, err := cmd.StdoutPipe()
	if err != nil {
		return nil, err
	}
	defer ready.Close()
	if err = cmd.Start(); err != nil {
		return nil, err
	}
	var reply object
	if err = json.NewDecoder(ready).Decode(&reply); err != nil || reply["error"] != nil {
		_ = cmd.Wait()
		if err != nil {
			return nil, fmt.Errorf("dashboard failed to start: %w", err)
		}
		return nil, fmt.Errorf("%v", reply["error"])
	}
	return reply, cmd.Process.Release()
}

func serveDashboard(root string, port int) (failure error) {
	defer func() {
		if failure != nil {
			json.NewEncoder(os.Stdout).Encode(object{"error": failure.Error()})
		}
	}()

	if err := os.MkdirAll(root, 0700); err != nil {
		return err
	}
	lock, err := os.OpenFile(filepath.Join(root, "dashboard.lock"), os.O_CREATE|os.O_RDWR, 0600)
	if err != nil {
		return err
	}
	defer lock.Close()
	if syscall.Flock(int(lock.Fd()), syscall.LOCK_EX|syscall.LOCK_NB) != nil {
		return errors.New("dashboard already running")
	}
	httpListener, err := net.Listen("tcp4", fmt.Sprintf("127.0.0.1:%d", port))
	if err != nil {
		return err
	}
	defer httpListener.Close()
	path := filepath.Join(root, "dashboard.sock")
	if err = os.Remove(path); err != nil && !os.IsNotExist(err) {
		return err
	}
	activity, err := net.Listen("unix", path)
	if err != nil {
		return err
	}
	defer activity.Close()
	if err = os.Chmod(path, 0600); err != nil {
		return err
	}
	d := &dashboard{root: root, stop: make(chan net.Conn, 1)}
	go func() {
		for {
			c, err := activity.Accept()
			if err != nil {
				return
			}
			go d.receive(c)
		}
	}()
	host := httpListener.Addr().String()
	server := &http.Server{Handler: d.handler(host), ReadHeaderTimeout: 5 * time.Second, WriteTimeout: 10 * time.Second, IdleTimeout: 30 * time.Second}
	json.NewEncoder(os.Stdout).Encode(object{"url": "http://" + host + "/", "pid": os.Getpid()})
	os.Stdout.Close()
	done := make(chan error, 1)
	go func() { done <- server.Serve(httpListener) }()
	select {
	case err := <-done:
		return err
	case c := <-d.stop:
		defer c.Close()
		server.Close()
		activity.Close()
		lock.Close()
		return json.NewEncoder(c).Encode(object{"ok": true})
	}
}
