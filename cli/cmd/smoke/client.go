package main

import (
	"bufio"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"strings"
	"syscall"
	"time"
)

func (r *runner) alive() bool {
	if r.gamePID <= 0 || syscall.Kill(r.gamePID, 0) != nil {
		return false
	}
	args, err := exec.Command("ps", "-ww", "-p", strconv.Itoa(r.gamePID), "-o", "command=").Output()
	return err == nil && strings.Contains(string(args), "-Dagent.socket="+r.socket)
}

func (r *runner) launch() (string, error) {
	cmd := exec.Command(r.cli, "--session", r.session, "launch", "--foreground", "--player", r.player)
	cmd.Env = r.env
	cmd.Dir = r.out
	// Own process group: terminal signals reach this harness, which then
	// closes the client in order.
	cmd.SysProcAttr = &syscall.SysProcAttr{Setpgid: true}
	stdout, err := cmd.StdoutPipe()
	if err != nil {
		return "", err
	}
	logFile, _ := os.Create(filepath.Join(r.out, "launcher.log"))
	cmd.Stderr = io.MultiWriter(&r.launcherErr, logFile)
	if err := cmd.Start(); err != nil {
		return "", err
	}
	r.createdSession = true
	r.launcher = cmd
	r.launcherDone = make(chan struct{})
	lines := make(chan string, 1)
	go func() {
		reader := bufio.NewReader(stdout)
		line, _ := reader.ReadString('\n')
		lines <- line
		io.Copy(logFile, reader)
		r.launcherExit = cmd.Wait()
		logFile.Close()
		close(r.launcherDone)
	}()
	r.artifact(filepath.Join(r.out, "launcher.log"))
	fmt.Fprintf(r.commands, "$ agent-minecraft --session %s launch --foreground --player %s  # background\n", r.session, r.player)

	var line string
	select {
	case line = <-lines:
	case <-r.ctx.Done():
		return "", errors.New("launch did not finish before the deadline")
	}
	var state object
	if err := json.Unmarshal([]byte(line), &state); err != nil {
		select {
		case <-r.launcherDone:
		case <-time.After(5 * time.Second):
		}
		return "", fmt.Errorf("launcher printed no state (%s); stderr: %s; log tail: %s",
			oneLine(line, 120), oneLine(r.launcherErr.String(), 300), r.logTail(8))
	}
	fmt.Fprintf(r.commands, "launch: %s\n", truncate([]byte(line), 4000))
	pid, _ := num(state, "pid")
	r.gamePID = int(pid)
	if r.gamePID <= 0 {
		return "", errors.New("launch reported no client pid")
	}
	if state["menu"] != true {
		return "", fmt.Errorf("launch returned before the title screen: screen=%v", str(state, "screen", "class"))
	}
	if get(state, "window", "hidden") != true {
		return "", fmt.Errorf("window is not hidden (window.hidden=%v)", get(state, "window", "hidden"))
	}
	focus := ""
	if get(state, "window", "focused") == true {
		focus = ", focused"
	}
	return fmt.Sprintf("pid %d, screen %v, hidden%s", r.gamePID, str(state, "screen", "class"), focus), nil
}

func (r *runner) logTail(n int) string {
	data, err := os.ReadFile(filepath.Join(r.sessionDir, "client.log"))
	if err != nil {
		return "(no client.log)"
	}
	lines := strings.Split(strings.TrimSpace(string(data)), "\n")
	if len(lines) > n {
		lines = lines[len(lines)-n:]
	}
	return strings.Join(lines, " | ")
}

// cleanup stops recording, closes the client and makes sure the launcher and
// game are gone, even after a timeout or interrupt.
func (r *runner) cleanup() {
	if r.launcher == nil {
		return
	}
	ctx, cancel := context.WithTimeout(context.Background(), cleanupBudget-5*time.Second)
	defer cancel()
	saved := r.ctx
	r.ctx = ctx
	defer func() { r.ctx = saved }()
	start := time.Now()
	var problems []string
	if r.gamePID == 0 {
		data, _ := os.ReadFile(filepath.Join(r.sessionDir, "pid"))
		r.gamePID, _ = strconv.Atoi(strings.TrimSpace(string(data)))
	}

	if r.recording && r.alive() {
		if res := r.exec(ctx, 30*time.Second, "", "record", "stop"); res.code != 0 {
			problems = append(problems, "record stop: "+res.message())
		}
		r.recording = false
	}
	exited := false
	select {
	case <-r.launcherDone:
		exited = true
	default:
	}
	if !exited && r.alive() {
		r.exec(ctx, 10*time.Second, "", "keyup", "all")
		if res := r.exec(ctx, 40*time.Second, "", "close"); res.code != 0 {
			problems = append(problems, "close: "+res.message())
		}
	}
	if !exited {
		select {
		case <-r.launcherDone:
			if r.launcherExit != nil {
				problems = append(problems, "launcher exited: "+r.launcherExit.Error())
			}
		case <-time.After(20 * time.Second):
			problems = append(problems, "launcher still running, sent SIGTERM")
			syscall.Kill(-r.launcher.Process.Pid, syscall.SIGTERM)
			select {
			case <-r.launcherDone:
			case <-time.After(10 * time.Second):
				syscall.Kill(-r.launcher.Process.Pid, syscall.SIGKILL)
			}
		}
	}
	if r.alive() {
		problems = append(problems, fmt.Sprintf("client %d still running, sent SIGTERM", r.gamePID))
		syscall.Kill(r.gamePID, syscall.SIGTERM)
		for end := time.Now().Add(15 * time.Second); r.alive() && time.Now().Before(end); {
			time.Sleep(200 * time.Millisecond)
		}
		if r.alive() {
			syscall.Kill(r.gamePID, syscall.SIGKILL)
			problems = append(problems, "client killed")
		}
	}
	if data, err := os.ReadFile(filepath.Join(r.sessionDir, "client.log")); err == nil {
		os.WriteFile(filepath.Join(r.out, "client.log"), data, 0o644)
		r.artifact(filepath.Join(r.out, "client.log"))
	}
	if res := r.execAs(ctx, 20*time.Second, "", "sessions"); res.code == 0 && strings.Contains(string(res.stdout), `"`+r.session+`"`) {
		problems = append(problems, "session still listed after cleanup")
	}
	c := check{Name: "cleanup", Status: pass, Detail: "client closed, launcher exited", Seconds: round(time.Since(start).Seconds())}
	if len(problems) > 0 {
		c.Status, c.Detail = fail, strings.Join(problems, "; ")
	}
	r.add(c)
}
