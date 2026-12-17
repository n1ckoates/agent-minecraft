// Package session launches and controls live clients. Each client listens on
// a private Unix socket in its session directory and replies with JSON.
package session

import (
	"errors"
	"fmt"
	"os"
	"regexp"
	"strconv"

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
func (s *Session) Execute(a []string) (result object, failure error) {
	if a[0] != "sessions" && a[0] != "batch" {
		finish := s.observe(a)
		defer func() { finish(result, failure) }()
	}
	return s.execute(a)
}

func (s *Session) execute(a []string) (object, error) {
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
			result, err := s.request(request{Op: a[0]})
			if err == nil {
				err = s.waitExit(pid)
			}
			return result, err
		default:
			return s.request(request{Op: a[0]})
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
		return s.request(request{Op: "connect", Port: p})
	case "record":
		wire, err := recording.Args(a, s.root)
		if err != nil {
			return nil, err
		}
		result, err := s.request(request{Op: "record", Action: wire.Action, Path: wire.Path, FPS: wire.FPS, ContactSheet: wire.ContactSheet})
		if err == nil && wire.Action == "stop" {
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
	result, err := s.request(step.req)
	if err == nil {
		err = step.publish(s.dir, result)
	}
	return result, err
}
