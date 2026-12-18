package session

import (
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"time"
)

// protocolVersion is the typed request format. Clients from other releases
// reject it, so close them before upgrading.
const protocolVersion = 3

// request is one command for the client. The CLI checks syntax and joins
// text. Numbers stay as typed, because the client checks them against game
// rules and reports failures per batch step.
type request struct {
	Annotate     bool      `json:"annotate,omitempty"`
	Shift        bool      `json:"shift,omitempty"`
	Right        bool      `json:"right,omitempty"`
	V            int       `json:"v,omitempty"`
	Op           string    `json:"op"`
	Name         string    `json:"name,omitempty"`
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
	Ref          string    `json:"ref,omitempty"`
	Radius       string    `json:"radius,omitempty"`
	Type         string    `json:"type,omitempty"`
	Since        string    `json:"since,omitempty"`
	Timeout      string    `json:"timeout,omitempty"`
	Gone         bool      `json:"gone,omitempty"`
	Clear        bool      `json:"clear,omitempty"`
	Args         []string  `json:"args,omitempty"`
	Action       string    `json:"action,omitempty"`
	Path         string    `json:"path,omitempty"`
	FPS          string    `json:"fps,omitempty"`
	ContactSheet bool      `json:"contactSheet,omitempty"`
	Continue     bool      `json:"continue,omitempty"`
	Steps        []request `json:"steps,omitempty"`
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
	r.V = protocolVersion
	if err := json.NewEncoder(conn).Encode(r); err != nil {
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
