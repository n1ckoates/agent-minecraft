package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"os"
	"os/exec"
	"path/filepath"
	"slices"
	"strings"
	"time"
)

func (r *runner) scenario() {
	fmt.Println("smoke: preflight")
	if !r.preflight() {
		return
	}
	fmt.Println("smoke: client")
	if !r.step("launch hidden foreground", r.launch) {
		return
	}
	if !r.menu() {
		return
	}
	if r.server == "" {
		r.add(check{Name: "server phase", Status: skip, Detail: "no --server given"})
		r.final()
		return
	}
	fmt.Println("smoke: server " + r.server)
	r.play()
	r.final()
}

func (r *runner) preflight() bool {
	ok := r.step("CLI available", func() (string, error) {
		info, err := os.Stat(r.cli)
		if err != nil {
			return "", err
		}
		if info.Mode()&0o111 == 0 {
			return "", fmt.Errorf("%s is not executable", r.cli)
		}
		res := r.execAs(r.ctx, 120*time.Second, "", "--help")
		if res.code != 0 || !strings.Contains(string(res.stdout), "launch") {
			return "", fmt.Errorf("--help failed: %s", res.message())
		}
		v := r.execAs(r.ctx, 30*time.Second, "", "--version")
		var o object
		if v.code != 0 || json.Unmarshal(v.stdout, &o) != nil || str(o, "version") == "" || str(o, "minecraft") == "" || str(o, "fabricLoader") == "" || o["java"] == nil {
			return "", fmt.Errorf("invalid --version response: %s", v.message())
		}
		return fmt.Sprintf("%s, tool %v, Minecraft %v, Fabric Loader %v, Java %v", r.cli, o["version"], o["minecraft"], o["fabricLoader"], o["java"]), nil
	})
	ok = ok && r.step("fresh session", func() (string, error) {
		if _, err := os.Stat(r.sessionDir); err == nil {
			return "", fmt.Errorf("%s already exists", r.sessionDir)
		}
		o, err := r.call("sessions")
		if err != nil {
			return "", err
		}
		names := []string{}
		for _, s := range objects(o, "sessions") {
			names = append(names, str(s, "name"))
		}
		if slices.Contains(names, r.session) {
			return "", fmt.Errorf("session %s is already running", r.session)
		}
		return fmt.Sprintf("%s, %d other running", r.session, len(names)), nil
	})
	r.step("FFmpeg for recording", func() (string, error) {
		bin := r.ffmpeg()
		if bin == "" {
			return "", errors.New("no executable .runtime/bin/ffmpeg and no ffmpeg on PATH; recording cannot work")
		}
		ctx, cancel := context.WithTimeout(r.ctx, 10*time.Second)
		defer cancel()
		out, err := exec.CommandContext(ctx, bin, "-hide_banner", "-encoders").Output()
		if err != nil {
			return "", fmt.Errorf("%s -encoders: %v", bin, err)
		}
		r.rep.FFmpeg = bin
		if !bytes.Contains(out, []byte("libx264")) {
			return "", fmt.Errorf("%s lacks libx264 needed for MP4", bin)
		}
		return bin, nil
	})
	r.step("diagnostics without a client", func() (string, error) {
		if _, err := r.refuse(r.own("snapshot"), "session unavailable", "launch", "client.log"); err != nil {
			return "", fmt.Errorf("snapshot before launch: %w", err)
		}
		if _, err := r.refuse(r.own("connect", "192.0.2.1:25565"), "127.0.0.1"); err != nil {
			return "", fmt.Errorf("non-loopback connect: %w", err)
		}
		if _, err := r.refuse([]string{"--session", "bad name", "sessions"}, "--session NAME"); err != nil {
			return "", fmt.Errorf("invalid session name: %w", err)
		}
		if _, err := r.refuse(r.own("record", "start", filepath.Join(r.out, "bad.avi")), ".mp4"); err != nil {
			return "", fmt.Errorf("bad video extension: %w", err)
		}
		if _, err := r.refuse(r.own("launch", "--player", "bad name!"), "--player NAME"); err != nil {
			return "", fmt.Errorf("invalid player: %w", err)
		}
		if _, err := os.Stat(filepath.Join(r.sessionDir, "pid")); err == nil {
			return "", errors.New("a rejected launch left a pid file")
		}
		return "5 rejections with JSON errors", nil
	})
	if r.server != "" {
		ok = ok && r.step("server reachable", func() (string, error) {
			_, p, _ := net.SplitHostPort(r.server)
			conn, err := net.DialTimeout("tcp4", "127.0.0.1:"+p, 3*time.Second)
			if err != nil {
				return "", fmt.Errorf("nothing listening on 127.0.0.1:%s; start the trusted test server first: %w", p, err)
			}
			conn.Close()
			return "127.0.0.1:" + p, nil
		})
	}
	return ok
}

func (r *runner) menu() bool {
	var screen string
	ok := r.step("listed in sessions", func() (string, error) {
		o, err := r.call("sessions")
		if err != nil {
			return "", err
		}
		for _, s := range objects(o, "sessions") {
			if str(s, "name") == r.session {
				if pid, _ := num(s, "pid"); int(pid) != r.gamePID {
					return "", fmt.Errorf("sessions lists pid %v, launch reported %d", pid, r.gamePID)
				}
				return str(s, "log"), nil
			}
		}
		return "", errors.New("session missing from sessions")
	})
	ok = ok && r.step("title screen", func() (string, error) {
		// The first wait retries until the client socket is listening.
		if _, err := r.call("wait", "menu"); err != nil {
			return "", err
		}
		o, err := r.call("snapshot")
		if err != nil {
			return "", err
		}
		screen = str(o, "screen", "class")
		if screen == "" || o["world"] != nil || o["player"] != nil {
			return "", fmt.Errorf("unexpected menu state: screen=%v world=%v player=%v", o["screen"], o["world"], o["player"])
		}
		if _, err := r.call("wait", "screen", screen); err != nil {
			return "", err
		}
		var labels []string
		var button object
		for _, w := range objects(o, "screen", "widgets") {
			if _, ok := num(w, "w"); !ok || !strings.HasPrefix(str(w, "ref"), "@w") {
				return "", fmt.Errorf("widget lacks ref or bounds: %s", truncate(mustJSON(w), 200))
			}
			if t := str(w, "text"); t != "" {
				labels = append(labels, t)
				if button == nil {
					button = w
				}
			}
		}
		if len(labels) < 2 {
			return "", fmt.Errorf("title screen exposes %d labelled widgets", len(labels))
		}
		detail, err := r.call("inspect", str(button, "ref"))
		if err != nil {
			return "", err
		}
		if str(detail, "text") != str(button, "text") || detail["visible"] != true {
			return "", fmt.Errorf("inspect %s: %s", str(button, "ref"), truncate(mustJSON(detail), 200))
		}
		again, err := r.call("snapshot")
		if err != nil {
			return "", err
		}
		if w := objects(again, "screen", "widgets"); len(w) == 0 || str(w[0], "ref") != str(objects(o, "screen", "widgets")[0], "ref") {
			return "", errors.New("widget refs changed between snapshots of the same screen")
		}
		if g, _ := num(o, "pointer", "guiWidth"); g <= 0 {
			return "", errors.New("pointer has no GUI size")
		}
		if get(o, "window", "hidden") != true {
			return "", errors.New("window became visible")
		}
		return fmt.Sprintf("%s, %d labelled widgets", screen, len(labels)), nil
	})
	if !ok {
		return false
	}
	r.step("client ticks", func() (string, error) {
		a, err := r.call("snapshot")
		if err != nil {
			return "", err
		}
		rows, err := r.batch([]string{"wait", "ticks", "10"}, []string{"snapshot"})
		if err != nil {
			return "", err
		}
		t0, _ := num(a, "tick")
		t1, _ := num(rows[1], "tick")
		if t1-t0 < 10 {
			return "", fmt.Errorf("tick advanced %v over a 10 tick wait", t1-t0)
		}
		return fmt.Sprintf("tick %.0f → %.0f", t0, t1), nil
	})
	r.step("menu screenshot", func() (string, error) { return r.screenshot("menu") })
	r.step("event stream", func() (string, error) {
		o, err := r.call("events")
		if err != nil {
			return "", err
		}
		c, ok := num(o, "cursor")
		if _, hasDropped := num(o, "dropped"); !ok || !hasDropped || get(o, "events") == nil {
			return "", fmt.Errorf("events lacks cursor, dropped or events: %v", truncate(mustJSON(o), 200))
		}
		cleared, err := r.call("events", "clear")
		if err != nil {
			return "", err
		}
		if c2, _ := num(cleared, "cursor"); c2 < c {
			return "", fmt.Errorf("clear moved the cursor back from %v to %v", c, c2)
		}
		after, err := r.call("events")
		if err != nil {
			return "", err
		}
		for _, e := range objects(after, "events") {
			if s, _ := num(e, "seq"); s <= c {
				return "", fmt.Errorf("event seq %v from before the clear reappeared", s)
			}
		}
		if _, err := r.refuse(r.own("events", "--since", "999999999"), "cursor"); err != nil {
			return "", fmt.Errorf("future cursor: %w", err)
		}
		return fmt.Sprintf("cursor %.0f, %d events before clear", c, len(objects(o, "events"))), nil
	})
	r.step("menu diagnostics", func() (string, error) {
		o, err := r.call("inspect", "0", "64", "0")
		if err != nil {
			return "", err
		}
		if str(o, "status") != "no_world" || o["ref"] != nil {
			return "", fmt.Errorf("block without a world: %v", truncate(mustJSON(o), 200))
		}
		if _, err := r.refuse(r.own("inspect", "@e999999"), "Unknown ref"); err != nil {
			return "", fmt.Errorf("unknown entity ref: %w", err)
		}
		if _, err := r.refuse(r.own("look", "0", "0"), "Not in play"); err != nil {
			return "", fmt.Errorf("look on the menu: %w", err)
		}
		if _, err := r.refuse(r.own("wait", "ticks", "0")); err != nil {
			return "", fmt.Errorf("wait ticks 0: %w", err)
		}
		if _, err := r.refuse(r.own("reconnect"), "Connect"); err != nil {
			return "", fmt.Errorf("reconnect before connect: %w", err)
		}
		if _, err := r.refuse(r.own("record", "stop"), "No active recording"); err != nil {
			return "", fmt.Errorf("record stop while idle: %w", err)
		}
		return "no_world block, 5 rejections", nil
	})
	r.step("client options", r.options)
	r.step("menu recording", func() (string, error) {
		return r.clip("menu", func() error {
			_, err := r.batch([]string{"wait", "ticks", "50"})
			return err
		})
	})
	return true
}

// options changes settings in one batch, checks the client applied them,
// rejects invalid values and restores the originals.
func (r *runner) options() (string, error) {
	o, err := r.call("options")
	if err != nil {
		return "", err
	}
	before := map[string]string{}
	for _, name := range []string{"fov", "guiScale", "resolution", "hideGui"} {
		v := get(o, "options", name, "value")
		if v == nil {
			return "", fmt.Errorf("options lacks %s", name)
		}
		before[name] = fmt.Sprint(v)
	}
	rows, err := r.batch([]string{"options", "fov", "90"}, []string{"options", "guiScale", "3"}, []string{"options", "resolution", "1280x720"}, []string{"options", "hideGui", "true"}, []string{"snapshot"})
	if err != nil {
		return "", err
	}
	if scale, _ := num(rows[4], "pointer", "guiScale"); scale != 3 {
		return "", fmt.Errorf("guiScale %v after setting 3", scale)
	}
	if str(rows[2], "value") != "1280x720" || str(rows[2], "previous") != before["resolution"] {
		return "", fmt.Errorf("resolution reply %v", truncate(mustJSON(rows[2]), 200))
	}
	shot, err := r.screenshot("options")
	if err != nil {
		return "", err
	}
	if !strings.HasPrefix(shot, "1280x720,") {
		return "", fmt.Errorf("screenshot after resolution 1280x720: %s", shot)
	}
	if _, err := r.refuse(r.own("options", "fov", "200"), "Expected fov from 30 to 110"); err != nil {
		return "", err
	}
	if _, err := r.refuse(r.own("options", "zoom", "2"), "Unknown option"); err != nil {
		return "", err
	}
	var restore [][]string
	for name, v := range before {
		restore = append(restore, []string{"options", name, v})
	}
	if _, err := r.batch(restore...); err != nil {
		return "", fmt.Errorf("restore: %w", err)
	}
	return "4 changed and restored, " + shot, nil
}

func mustJSON(v any) []byte { b, _ := json.Marshal(v); return b }

func (r *runner) final() {
	r.step("final state", func() (string, error) {
		o, err := r.call("snapshot")
		if err != nil {
			return "", err
		}
		if get(o, "window", "hidden") != true {
			return "", errors.New("window is no longer hidden")
		}
		if held := stringList(o, "heldKeys"); len(held) > 0 {
			return "", fmt.Errorf("keys still held: %v", held)
		}
		if o["world"] != nil {
			if _, err := r.call("disconnect"); err != nil {
				return "", err
			}
		}
		return "hidden, no held keys", nil
	})
}
