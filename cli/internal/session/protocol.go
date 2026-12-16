package session

import (
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"os"
	"path/filepath"
	"strconv"
	"time"
)

// protocolVersion is the typed request format. Clients that accept it write
// protocolMarker with their PID before binding the socket. Clients without a
// matching marker, such as an earlier release left running, receive the
// positional arrays from legacy.
const (
	protocolVersion = 2
	protocolMarker  = "protocol.json"
)

// request is one command for the client. The CLI checks syntax and joins
// text. Numbers stay as typed, because the client checks them against game
// rules and reports failures per batch step.
type request struct {
	V            int       `json:"v,omitempty"`
	Op           string    `json:"op"`
	Condition    string    `json:"condition,omitempty"`
	Value        string    `json:"value,omitempty"`
	Text         string    `json:"text,omitempty"`
	Key          string    `json:"key,omitempty"`
	Ticks        string    `json:"ticks,omitempty"`
	Slot         string    `json:"slot,omitempty"`
	Port         string    `json:"port,omitempty"`
	Yaw          string    `json:"yaw,omitempty"`
	Pitch        string    `json:"pitch,omitempty"`
	At           []string  `json:"at,omitempty"`
	Entity       string    `json:"entity,omitempty"`
	Radius       string    `json:"radius,omitempty"`
	Since        string    `json:"since,omitempty"`
	New          bool      `json:"new,omitempty"`
	Gone         bool      `json:"gone,omitempty"`
	Clear        bool      `json:"clear,omitempty"`
	Args         []string  `json:"args,omitempty"`
	Action       string    `json:"action,omitempty"`
	Path         string    `json:"path,omitempty"`
	FPS          string    `json:"fps,omitempty"`
	ContactSheet bool      `json:"contactSheet,omitempty"`
	Bail         bool      `json:"bail,omitempty"`
	Steps        []request `json:"steps,omitempty"`
}

// legacy returns the positional arguments that released clients expect.
func (r request) legacy() []string {
	a := []string{r.Op}
	switch r.Op {
	case "connect":
		a = append(a, r.Port)
	case "record":
		a = append(a, r.Action)
		if r.Action == "start" {
			a = append(a, r.Path, r.FPS, strconv.FormatBool(r.ContactSheet))
		}
	case "events":
		if r.Clear {
			a = append(a, "clear")
		} else if r.Since != "" {
			a = append(a, "--since", r.Since)
		}
	case "block":
		a = append(a, r.At...)
	case "wait":
		a = append(a, r.Condition)
		switch r.Condition {
		case "ticks":
			a = append(a, r.Ticks)
		case "block":
			a = append(append(a, r.At...), r.Value)
		case "position":
			a = append(a, r.At...)
			if r.Radius != "" {
				a = append(a, "--radius", r.Radius)
			}
		case "chat", "sound":
			a = append(a, r.Value)
			if r.Since != "" {
				a = append(a, "--since", r.Since)
			} else if r.New {
				a = append(a, "--new")
			}
		default:
			if r.Value != "" {
				a = append(a, r.Value)
			}
			if r.Gone {
				a = append(a, "--gone")
			}
		}
	case "keydown", "keyup", "press":
		a = append(a, r.Key)
	case "move":
		a = append(a, r.Key, r.Ticks)
	case "command", "type":
		a = append(a, r.Text)
	case "mouse":
		a = append(a, r.Args...)
	case "look":
		a = append(a, r.Yaw, r.Pitch)
	case "look-at":
		if r.Entity != "" {
			a = append(a, "entity", r.Entity)
		} else {
			a = append(a, r.At...)
		}
	case "slot":
		a = append(a, r.Slot)
	case "batch":
		steps := make([][]string, len(r.Steps))
		for i, st := range r.Steps {
			steps[i] = st.legacy()
		}
		wire, _ := json.Marshal(steps)
		a = append(a, strconv.FormatBool(r.Bail), string(wire))
	}
	return a
}

// protocol reports the request format the running client accepts. The marker
// must name the PID this session launched, so a marker left by an earlier
// client never applies to a released client started later.
func (s *Session) protocol() int {
	data, err := os.ReadFile(filepath.Join(s.dir, protocolMarker))
	var marker struct {
		Protocol int `json:"protocol"`
		PID      int `json:"pid"`
	}
	if err != nil || json.Unmarshal(data, &marker) != nil || marker.PID <= 0 || marker.PID != s.pid() {
		return 1
	}
	return marker.Protocol
}

// request sends one request and reads one reply. It never retries after
// connecting, because the client may already have acted.
func (s *Session) request(r request) (object, error) {
	deadline := time.Now().Add(70 * time.Second)
	if r.Op == "batch" {
		deadline = time.Now().Add(140 * time.Second)
	}
	var conn net.Conn
	for {
		c, err := net.DialTimeout("unix", s.socket, 2*time.Second)
		if err == nil {
			conn = c
			break
		}
		if r.Op != "wait" || r.Condition != "menu" || time.Until(deadline) < 10*time.Second {
			return nil, fmt.Errorf("session unavailable, run launch first (%s): %w", s.log, err)
		}
		time.Sleep(100 * time.Millisecond)
	}
	defer conn.Close()
	if err := conn.SetDeadline(deadline); err != nil {
		return nil, err
	}
	var wire any
	if s.protocol() >= protocolVersion {
		r.V = protocolVersion
		wire = r
	} else {
		wire = r.legacy()
	}
	if err := json.NewEncoder(conn).Encode(wire); err != nil {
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
