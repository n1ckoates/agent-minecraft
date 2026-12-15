package main

import (
	"bufio"
	"crypto/md5"
	"errors"
	"fmt"
	"os"
	"os/exec"
	"os/signal"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
	"syscall"
	"time"
)

type session struct {
	root, dir, socket, log string
	child                  *exec.Cmd
	exited                 chan error
	signals                chan os.Signal
}

func newSession(root, name string) *session {
	dir := filepath.Join(root, ".sessions", name)
	return &session{root: root, dir: dir, socket: filepath.Join(dir, "control.sock"), log: filepath.Join(dir, "client.log")}
}

func (s *session) pid() int {
	data, _ := os.ReadFile(filepath.Join(s.dir, "pid"))
	n, _ := strconv.Atoi(strings.Split(strings.TrimSpace(string(data)), " ")[0])
	return n
}

// PID reuse must not make a stale session look alive. Check the launch argument
// only for lifecycle commands, never in the hot path of a socket request.
func (s *session) alive(pid int) bool {
	if pid <= 0 || syscall.Kill(pid, 0) != nil {
		return false
	}
	args, err := exec.Command("ps", "-ww", "-p", strconv.Itoa(pid), "-o", "command=").Output()
	return err == nil && strings.Contains(string(args), "-Dagent.socket="+s.socket+" ")
}

func listSessions(root string) (object, error) {
	dirs, err := os.ReadDir(filepath.Join(root, ".sessions"))
	if err != nil && !errors.Is(err, os.ErrNotExist) {
		return nil, err
	}
	rows := []object{}
	for _, d := range dirs {
		if !d.IsDir() || !sessionName.MatchString(d.Name()) {
			continue
		}
		s := newSession(root, d.Name())
		if pid := s.pid(); s.alive(pid) {
			rows = append(rows, object{"name": d.Name(), "pid": pid, "log": s.log})
		}
	}
	return object{"sessions": rows}, nil
}

type launchOptions struct {
	player             string
	foreground, headed bool
}

var playerPattern = regexp.MustCompile(`^[A-Za-z0-9_]{1,16}$`)

func parseLaunch(args []string) (launchOptions, error) {
	var opts launchOptions
	for i := 0; i < len(args); i++ {
		switch args[i] {
		case "--player":
			i++
			if i == len(args) || opts.player != "" || !playerPattern.MatchString(args[i]) {
				return opts, errors.New("expected one --player NAME (1–16 letters, digits or _)")
			}
			opts.player = args[i]
		case "--foreground":
			opts.foreground = true
		case "--headed":
			opts.headed = true
		default:
			return opts, fmt.Errorf("unknown launch option %q", args[i])
		}
	}
	if opts.player == "" {
		opts.player = "AgentMC"
	}
	return opts, nil
}

func offlineUUID(player string) string {
	id := md5.Sum([]byte("OfflinePlayer:" + player))
	id[6] = id[6]&15 | 0x30
	id[8] = id[8]&63 | 0x80
	return fmt.Sprintf("%x-%x-%x-%x-%x", id[:4], id[4:6], id[6:8], id[8:10], id[10:])
}

const defaults = `onboardAccessibility:false
tutorialStep:none
pauseOnLostFocus:false
soundCategory_master:0.0
gamma:0.0
renderDistance:7
simulationDistance:5
maxFps:60
guiScale:2
`

func (s *session) launch(args []string) (object, error) {
	opts, err := parseLaunch(args)
	if err != nil {
		return nil, err
	}
	if len(s.socket) >= 104 {
		return nil, errors.New("checkout path too long for Unix socket, shorten path or session name")
	}
	if err = os.MkdirAll(s.dir, 0700); err != nil {
		return nil, err
	}
	if err = os.Chmod(s.dir, 0700); err != nil {
		return nil, err
	}
	lock, err := os.OpenFile(filepath.Join(s.dir, "launch.lock"), os.O_CREATE|os.O_WRONLY, 0600)
	if err != nil {
		return nil, err
	}
	defer lock.Close()
	if syscall.Flock(int(lock.Fd()), syscall.LOCK_EX|syscall.LOCK_NB) != nil || s.alive(s.pid()) {
		return nil, errors.New("session already running, try snapshot or another --session")
	}
	if err = os.Remove(s.socket); err != nil && !errors.Is(err, os.ErrNotExist) {
		return nil, err
	}
	rt, err := s.runtime()
	if err != nil {
		return nil, err
	}
	game := filepath.Join(s.dir, "game")
	if err = os.MkdirAll(filepath.Join(game, "mods"), 0700); err != nil {
		return nil, err
	}
	mod, err := os.ReadFile(filepath.Join(s.root, "build/install/agent-minecraft/mod/agent-minecraft-mod.jar"))
	if err != nil {
		return nil, err
	}
	if err = os.WriteFile(filepath.Join(game, "mods", "agent-minecraft.jar"), mod, 0600); err != nil {
		return nil, err
	}
	options := filepath.Join(game, "options.txt")
	if _, err = os.Stat(options); os.IsNotExist(err) {
		if err = os.WriteFile(options, []byte(defaults), 0600); err != nil {
			return nil, err
		}
	}
	jvm := []string{"-Xmx2500M", "-Dagent.ffmpeg=" + ffmpeg(s.root), "-Dagent.socket=" + s.socket}
	if !opts.headed {
		jvm = append(jvm, "-Dagent.hidden=true", "-Dapple.awt.UIElement=true")
	}
	jvm = append(jvm, rt.JVMArgs...)
	jvm = append(jvm, "-cp", strings.Join(rt.Classpath, string(os.PathListSeparator)), rt.MainClass, "--offlineDeveloperMode", "--username", opts.player, "--uuid", offlineUUID(opts.player), "--accessToken", "0", "--version", rt.MinecraftVersion, "--versionType", "release", "--gameDir", game, "--assetsDir", rt.Assets, "--assetIndex", rt.AssetIndex, "--width", "960", "--height", "540")
	cmd := exec.Command("java", jvm...)
	cmd.Dir = game
	if !opts.headed {
		cmd.Env = append(os.Environ(), "SDL_MAC_BACKGROUND_APP=1", "SDL_WINDOW_ACTIVATE_WHEN_SHOWN=0")
	}
	log, err := os.Create(s.log)
	if err != nil {
		return nil, err
	}
	defer log.Close()
	cmd.Stdout, cmd.Stderr = log, log
	cmd.SysProcAttr = &syscall.SysProcAttr{Setsid: true}
	s.signals = make(chan os.Signal, 1)
	signal.Notify(s.signals, os.Interrupt, syscall.SIGTERM, syscall.SIGHUP)
	if err = cmd.Start(); err != nil {
		return nil, err
	}
	s.exited = make(chan error, 1)
	go func() { s.exited <- cmd.Wait() }()
	pid := cmd.Process.Pid
	if err = os.WriteFile(filepath.Join(s.dir, "pid"), []byte(strconv.Itoa(pid)), 0600); err != nil {
		cmd.Process.Kill()
		return nil, err
	}
	until := time.After(100 * time.Second)
	timer := time.NewTicker(150 * time.Millisecond)
	defer timer.Stop()
	for {
		select {
		case <-s.signals:
			cmd.Process.Signal(syscall.SIGTERM)
			return nil, errors.New("launch interrupted")
		case <-s.exited:
			return nil, s.startupError("client exited during startup")
		case <-until:
			cmd.Process.Signal(syscall.SIGTERM)
			return nil, s.startupError("client startup timed out")
		case <-timer.C:
			if _, err := os.Stat(s.socket); err != nil {
				continue
			}
			state, err := s.request([]string{"snapshot"})
			// A concurrent connect can consume the first menu tick.
			if err != nil || (state["menu"] != true && state["ready"] != true) {
				continue
			}
			state["pid"] = pid
			if opts.foreground {
				s.child = cmd
			}
			return state, nil
		}
	}
}

// Minecraft repeats the exception in its crash report. Show only the first
// compatibility report, without forwarding arbitrary log lines to the caller.
func (s *session) startupError(reason string) error {
	const marker = "AGENT_MINECRAFT_ACCESS: "
	var report []string
	if log, err := os.Open(s.log); err == nil {
		defer log.Close()
		lines := bufio.NewScanner(log)
		lines.Buffer(nil, 1024*1024)
		for lines.Scan() {
			_, detail, found := strings.Cut(lines.Text(), marker)
			if !found {
				if len(report) > 0 {
					break
				}
				continue
			}
			if len(report) > 0 && strings.HasPrefix(detail, "Minecraft ") {
				break
			}
			report = append(report, detail)
		}
	}
	if len(report) > 0 {
		reason += "\n" + strings.Join(report, "\n")
	}
	return fmt.Errorf("%s\nSee %s", reason, s.log)
}

func (s *session) waitForeground() error {
	select {
	case <-s.signals:
		s.child.Process.Signal(syscall.SIGTERM)
		<-s.exited
	case err := <-s.exited:
		if err != nil {
			return fmt.Errorf("client exited abnormally, see %s: %w", s.log, err)
		}
	}
	return nil
}
func (s *session) waitExit(pid int) error {
	end := time.Now().Add(20 * time.Second)
	for s.alive(pid) {
		if time.Now().After(end) {
			return fmt.Errorf("client still running, see %s", s.log)
		}
		time.Sleep(100 * time.Millisecond)
	}
	return nil
}
