// Package session launches and controls live clients. Each client listens on
// a private Unix socket in its session directory and replies with JSON.
package session

import (
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"os"
	"regexp"
	"strconv"
	"time"

	"github.com/n1ckoates/agent-minecraft/cli/internal/recording"
)

type object = map[string]any

var sessionName = regexp.MustCompile(`^[a-zA-Z0-9_-]{1,24}$`)
var loopback = regexp.MustCompile(`^(localhost|127\.0\.0\.1)(:([0-9]{1,5}))?$`)

// ValidName reports whether name can name a session directory.
func ValidName(name string) bool { return sessionName.MatchString(name) }

func port(address string) (string, error) {
	match := loopback.FindStringSubmatch(address)
	if match == nil {
		return "", errors.New("expected localhost[:PORT] or 127.0.0.1[:PORT]")
	}
	if match[3] == "" {
		return "25565", nil
	}
	n, _ := strconv.Atoi(match[3])
	if n < 1 || n > 65535 {
		return "", errors.New("invalid port")
	}
	return strconv.Itoa(n), nil
}

// Execute runs one session command, such as launch, snapshot or batch, and
// returns the client's reply. A batch reply holds "ok" and "results".
func (s *Session) Execute(a []string) (object, error) {
	switch a[0] {
	case "sessions", "close", "disconnect", "reconnect":
		if len(a) != 1 {
			return nil, fmt.Errorf("usage: %s", a[0])
		}
		switch a[0] {
		case "sessions":
			return listSessions(s.root)
		case "close":
			pid := s.pid()
			result, err := s.request(a)
			if err == nil {
				err = s.waitExit(pid)
			}
			return result, err
		default:
			return s.request(a)
		}
	case "launch":
		return s.launch(a[1:])
	case "connect":
		if len(a) != 2 {
			return nil, errors.New("usage: connect localhost[:PORT]")
		}
		p, err := port(a[1])
		if err != nil {
			return nil, err
		}
		return s.request([]string{"connect", p})
	case "record":
		wire, err := recording.Args(a, s.root)
		if err != nil {
			return nil, err
		}
		result, err := s.request(wire)
		if err == nil && a[1] == "stop" {
			err = recording.Finish(result, s.dir, s.root)
		}
		return result, err
	case "batch":
		return s.batch(a[1:], os.Stdin)
	}
	step, err := parseStep(a)
	if err != nil {
		return nil, err
	}
	result, err := s.request(step.args)
	if err == nil {
		err = step.publish(s.dir, result)
	}
	return result, err
}

func (s *Session) request(args []string) (object, error) {
	deadline := time.Now().Add(70 * time.Second)
	if args[0] == "batch" {
		deadline = time.Now().Add(140 * time.Second)
	}
	var conn net.Conn
	for {
		c, err := net.DialTimeout("unix", s.socket, 2*time.Second)
		if err == nil {
			conn = c
			break
		}
		if args[0] != "wait" || args[1] != "menu" || time.Until(deadline) < 10*time.Second {
			return nil, fmt.Errorf("session unavailable, run launch first (%s): %w", s.log, err)
		}
		time.Sleep(100 * time.Millisecond)
	}
	defer conn.Close()
	if err := conn.SetDeadline(deadline); err != nil {
		return nil, err
	}
	if err := json.NewEncoder(conn).Encode(args); err != nil {
		return nil, err
	}
	var reply object
	if err := json.NewDecoder(conn).Decode(&reply); err != nil {
		return nil, fmt.Errorf("client reply failed, see %s: %w", s.log, err)
	}
	if msg, ok := reply["error"].(string); ok {
		return nil, errors.New(msg)
	}
	return reply, nil
}
