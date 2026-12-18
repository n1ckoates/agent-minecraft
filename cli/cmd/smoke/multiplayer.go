package main

import (
	"errors"
	"fmt"
	"math"
	"path/filepath"
	"slices"
	"strconv"
	"strings"
	"time"
)

func (r *runner) play() {
	var state object
	if !r.step("connect", func() (string, error) {
		before, err := r.call("snapshot")
		if err != nil {
			return "", err
		}
		since, err := cursor(before)
		if err != nil {
			return "", err
		}
		if _, err := r.call("connect", r.server); err != nil {
			return "", fmt.Errorf("%w; log tail: %s", err, r.logTail(6))
		}
		if state, err = r.waitState("ready"); err != nil {
			return "", err
		}
		if str(state, "world", "dimension") == "" || str(state, "player", "name") != r.player {
			return "", fmt.Errorf("joined as %v in %v", get(state, "player", "name"), state["world"])
		}
		for _, key := range []string{"health", "food", "armor", "grounded", "mode", "xp"} {
			if get(state, "player", key) == nil {
				return "", fmt.Errorf("player lacks %s: %s", key, truncate(mustJSON(state["player"]), 300))
			}
		}
		events, err := r.call("events", "--since", since)
		if err != nil {
			return "", err
		}
		types := map[string]int{}
		for _, e := range objects(events, "events") {
			types[str(e, "type")]++
		}
		if types["world_join"] == 0 {
			return "", fmt.Errorf("no world_join event, saw %v", types)
		}
		p, _ := position(state, "player", "position")
		return fmt.Sprintf("%s (%s, %s) at %s, events %v", str(state, "world", "dimension"),
			str(state, "world", "biome"), str(state, "world", "weather"), p, types), nil
	}) {
		return
	}
	r.step("server resource packs", func() (string, error) {
		entries := objects(state, "packs", "server")
		if len(entries) == 0 {
			return "", skipf("server offered no pack")
		}
		o, err := r.waitState("pack")
		if err != nil {
			return "", err
		}
		return fmt.Sprintf("%d active, %d selected", len(objects(o, "packs", "server")), len(stringList(o, "packs", "selected"))), nil
	})
	r.step("world screenshot", func() (string, error) { return r.screenshot("world") })
	r.step("chat response", r.chat)
	r.step("TAB list", r.tab)
	r.step("keyboard", r.keyboard)
	r.step("movement", r.movement)
	r.step("hotbar", r.hotbar)
	r.step("inventory GUI mouse", r.inventory)
	r.step("entity inspection", r.entities)
	r.step("camera options", func() (string, error) {
		rows, err := r.batch([]string{"options", "perspective", "third_person_back"}, []string{"wait", "ticks", "2"}, []string{"snapshot"}, []string{"options", "perspective", "first_person"})
		if err != nil {
			return "", err
		}
		if str(rows[2], "camera", "perspective") != "third_person_back" || get(rows[2], "camera", "position") == nil {
			return "", fmt.Errorf("camera after third_person_back: %v", truncate(mustJSON(get(rows[2], "camera")), 200))
		}
		return "third_person_back detached the camera", nil
	})
	r.step("target inspection", r.target)
	r.step("world recording", func() (string, error) {
		return r.clip("world", func() error {
			o, err := r.call("snapshot")
			if err != nil {
				return err
			}
			yaw, _ := num(o, "player", "yaw")
			var steps [][]string
			for i := 1; i <= 8; i++ {
				steps = append(steps, []string{"look", fmtNum(math.Round(yaw + float64(i)*15)), "5"}, []string{"wait", "ticks", "5"})
			}
			_, err = r.batch(steps...)
			return err
		})
	})
	r.step("disconnect and reconnect", r.reconnect)
}

func (r *runner) chat() (string, error) {
	before, err := r.call("snapshot")
	if err != nil {
		return "", err
	}
	since, err := cursor(before)
	if err != nil {
		return "", err
	}
	if _, err := r.call("command", "list"); err != nil {
		return "", err
	}
	var text string
	for end := time.Now().Add(15 * time.Second); text == "" && time.Now().Before(end); {
		if _, err := r.call("wait", "ticks", "5"); err != nil {
			return "", err
		}
		o, err := r.call("events", "--since", since)
		if err != nil {
			return "", err
		}
		for _, e := range objects(o, "events") {
			if str(e, "type") == "chat" && strings.TrimSpace(str(e, "text")) != "" {
				text = str(e, "text")
				break
			}
		}
	}
	if text == "" {
		return "", errors.New("no chat event within 15s after /list")
	}
	// Exercise the fresh-match path with part of the reply.
	needle := strings.TrimSpace(strings.SplitN(text, "\n", 2)[0])
	if rs := []rune(needle); len(rs) > 24 {
		needle = string(rs[:24])
	}
	o, err := r.call("wait", "event", "chat", needle, "--since", since)
	if err != nil {
		return "", err
	}
	if !strings.Contains(str(o, "event", "text"), needle) || o["chat"] != nil {
		return "", fmt.Errorf("wait event chat --since replied %s", truncate(mustJSON(o), 200))
	}
	// Event waits are fresh by default, so an earlier line must not match.
	if _, err := r.refuse(r.own("wait", "event", "chat", needle, "--timeout", "500"), "Timed out"); err != nil {
		return "", fmt.Errorf("fresh chat wait: %w", err)
	}
	if o, err = r.call("snapshot"); err != nil {
		return "", err
	}
	if o["chat"] != nil {
		return "", errors.New("snapshot still carries chat history")
	}
	return fmt.Sprintf("/list → %q", oneLine(text, 80)), nil
}

func (r *runner) tab() (string, error) {
	path := filepath.Join(r.out, "tab.png")
	rows, err := r.batch(
		[]string{"keydown", "tab"}, []string{"wait", "ticks", "6"}, []string{"snapshot"},
		[]string{"screenshot", path}, []string{"keyup", "tab"}, []string{"wait", "ticks", "3"}, []string{"snapshot"})
	if err != nil {
		return "", err
	}
	open, closed := rows[2], rows[6]
	if get(open, "hud", "tab", "open") != true {
		return "", fmt.Errorf("hud.tab.open=%v while TAB is held", get(open, "hud", "tab", "open"))
	}
	if !slices.Contains(stringList(open, "heldKeys"), "tab") {
		return "", fmt.Errorf("heldKeys %v lacks tab", get(open, "heldKeys"))
	}
	var names []string
	for _, e := range objects(open, "hud", "tab", "players") {
		names = append(names, str(e, "name"))
	}
	if !slices.Contains(names, r.player) {
		return "", fmt.Errorf("TAB entries %v lack %s", names, r.player)
	}
	if get(closed, "hud", "tab", "open") == true || len(stringList(closed, "heldKeys")) > 0 {
		return "", fmt.Errorf("TAB still open after keyup (held %v)", get(closed, "heldKeys"))
	}
	r.artifact(path)
	detail, err := nonblank(path, 320, 180)
	if err != nil {
		return "", err
	}
	return fmt.Sprintf("%d entries, %s", len(names), detail), nil
}

func (r *runner) keyboard() (string, error) {
	rows, err := r.batch(
		[]string{"snapshot"}, []string{"press", "perspective"}, []string{"wait", "ticks", "3"}, []string{"snapshot"},
		[]string{"press", "perspective"}, []string{"wait", "ticks", "2"}, []string{"press", "perspective"},
		[]string{"wait", "ticks", "3"}, []string{"snapshot"})
	if err != nil {
		return "", err
	}
	first, second, last := str(rows[0], "camera", "perspective"), str(rows[3], "camera", "perspective"), str(rows[8], "camera", "perspective")
	if first == "" || first == second {
		return "", fmt.Errorf("perspective did not change: %q → %q", first, second)
	}
	if last != first {
		return "", fmt.Errorf("three perspective presses ended on %q, expected %q", last, first)
	}
	if _, err := r.call("keydown", "sneak"); err != nil {
		return "", err
	}
	held, err := r.call("snapshot")
	if err != nil {
		return "", err
	}
	if !slices.Contains(stringList(held, "heldKeys"), "sneak") {
		r.call("keyup", "all")
		return "", fmt.Errorf("standalone keydown sneak not held across calls: %v", get(held, "heldKeys"))
	}
	if _, err := r.call("keyup", "all"); err != nil {
		return "", err
	}
	released, err := r.call("snapshot")
	if err != nil {
		return "", err
	}
	if len(stringList(released, "heldKeys")) > 0 {
		return "", fmt.Errorf("keyup all left %v held", get(released, "heldKeys"))
	}
	return fmt.Sprintf("perspective %s → %s → %s, sneak held and released", first, second, last), nil
}

func (r *runner) movement() (string, error) {
	o, err := r.call("snapshot")
	if err != nil {
		return "", err
	}
	yaw, _ := num(o, "player", "yaw")
	target := math.Mod(math.Round(yaw)+45+180, 360) - 180
	rows, err := r.batch([]string{"look", fmtNum(target), "10"}, []string{"wait", "ticks", "1"}, []string{"snapshot"})
	if err != nil {
		return "", err
	}
	gotYaw, _ := num(rows[2], "player", "yaw")
	gotPitch, _ := num(rows[2], "player", "pitch")
	if math.Abs(math.Remainder(gotYaw-target, 360)) > 0.5 || math.Abs(gotPitch-10) > 0.5 {
		return "", fmt.Errorf("look %v 10 gave yaw %v pitch %v", target, gotYaw, gotPitch)
	}
	start, _ := position(rows[2], "player", "position")
	var moved string
	var end vec
	for _, dir := range []string{"forward", "back", "left", "right"} {
		rows, err := r.batch([]string{"move", dir, "12"}, []string{"wait", "ticks", "5"}, []string{"snapshot"})
		if err != nil {
			return "", err
		}
		p, _ := position(rows[2], "player", "position")
		if d := horizontal(start, p); d > 0.5 {
			moved, end = fmt.Sprintf("%s %.2f blocks", dir, d), p
			break
		}
	}
	if moved == "" {
		return "", errors.New("no movement direction changed the position; is movement allowed here?")
	}
	if _, err := r.call("wait", "position", fmtNum(end.x), fmtNum(end.y), fmtNum(end.z), "--radius", "1.5"); err != nil {
		return "", err
	}
	feet := []string{"inspect", strconv.Itoa(int(math.Floor(end.x))), strconv.Itoa(int(math.Floor(end.y - 0.01))), strconv.Itoa(int(math.Floor(end.z)))}
	below, err := r.call(feet...)
	if err != nil {
		return "", err
	}
	if str(below, "status") != "loaded" || str(below, "id") == "" || !strings.HasPrefix(str(below, "ref"), "@b") {
		return "", fmt.Errorf("block under the player: %s", truncate(mustJSON(below), 200))
	}
	jump, err := r.batch([]string{"snapshot"}, []string{"keydown", "jump"}, []string{"wait", "ticks", "4"}, []string{"snapshot"}, []string{"keyup", "jump"},
		[]string{"wait", "grounded", "--timeout", "3000"}, []string{"wait", "stationary", "--timeout", "3000"})
	if err != nil {
		return "", err
	}
	if _, ok := position(jump[6], "position"); !ok {
		return "", fmt.Errorf("wait stationary replied %s", truncate(mustJSON(jump[6]), 200))
	}
	y0, _ := num(jump[0], "player", "position", "y")
	y1, _ := num(jump[3], "player", "position", "y")
	detail := fmt.Sprintf("look ok, %s to %s, standing on %s", moved, end, str(below, "id"))
	if y1-y0 < 0.3 {
		return "", warnf("%s; jump rose only %.2f (ceiling or disabled jump?)", detail, y1-y0)
	}
	return fmt.Sprintf("%s, jump +%.2f", detail, y1-y0), nil
}

func (r *runner) hotbar() (string, error) {
	o, err := r.call("snapshot")
	if err != nil {
		return "", err
	}
	original, _ := num(o, "player", "selected")
	var items []object
	for _, it := range objects(o, "inventory") {
		if n, err := strconv.Atoi(strings.TrimPrefix(str(it, "ref"), "@s")); err == nil && n <= 9 {
			items = append(items, it)
		}
	}
	other := "2"
	if original == 2 {
		other = "3"
	}
	rows, err := r.batch([]string{"slot", other}, []string{"wait", "ticks", "1"}, []string{"snapshot"},
		[]string{"slot", strconv.Itoa(int(original))}, []string{"wait", "ticks", "1"}, []string{"snapshot"})
	if err != nil {
		return "", err
	}
	if s, _ := num(rows[2], "player", "selected"); strconv.Itoa(int(s)) != other {
		return "", fmt.Errorf("slot %s selected %v", other, s)
	}
	if s, _ := num(rows[5], "player", "selected"); s != original {
		return "", fmt.Errorf("restoring slot %v selected %v", original, s)
	}
	var names []string
	for _, it := range items {
		names = append(names, fmt.Sprintf("%s:%s", str(it, "ref"), str(it, "item")))
	}
	if len(items) == 0 {
		return "", warnf("hotbar is empty; slot selection ok")
	}
	detail, err := r.call("inspect", str(items[0], "ref"))
	if err != nil {
		return "", err
	}
	if str(detail, "item") != str(items[0], "item") || get(detail, "tooltip") == nil {
		return "", fmt.Errorf("inspect %s: %s", str(items[0], "ref"), truncate(mustJSON(detail), 300))
	}
	return fmt.Sprintf("slot %v ↔ %s, items %s", original, other, strings.Join(names, " ")), nil
}

func (r *runner) inventory() (string, error) {
	rows, err := r.batch([]string{"press", "inventory"}, []string{"wait", "ticks", "5"}, []string{"snapshot"})
	if err != nil {
		return "", err
	}
	defer r.closeScreen()
	open := rows[2]
	screen := str(open, "screen", "class")
	if screen == "" {
		return "", errors.New("inventory key opened no screen")
	}
	if _, err := r.call("wait", "screen", screen); err != nil {
		return "", err
	}
	// Shown player slots carry their bounds, empty or not.
	var target object
	var item string
	shown := 0
	for _, s := range objects(open, "inventory") {
		if _, ok := num(s, "x"); !ok {
			continue
		}
		shown++
		if target == nil && str(s, "item") != "" {
			target, item = s, str(s, "item")
		}
	}
	minimum := 36
	if screen == "CreativeModeInventoryScreen" {
		minimum = 9 // Only the hotbar is visible on the default creative tab.
	}
	if shown < minimum {
		return "", fmt.Errorf("%s shows bounds for %d player slots, want at least %d", screen, shown, minimum)
	}
	gw, _ := num(open, "pointer", "guiWidth")
	gh, _ := num(open, "pointer", "guiHeight")
	cx, cy := math.Round(gw/2), math.Round(gh/2)
	if target != nil {
		x, _ := num(target, "x")
		y, _ := num(target, "y")
		w, _ := num(target, "w")
		h, _ := num(target, "h")
		cx, cy = x+math.Floor(w/2), y+math.Floor(h/2)
		detail, err := r.call("inspect", str(target, "ref"))
		if err != nil {
			return "", err
		}
		if dx, _ := num(detail, "x"); dx != x || str(detail, "item") != item {
			return "", fmt.Errorf("inspect %s: %s", str(target, "ref"), truncate(mustJSON(detail), 300))
		}
	}
	X, Y := fmtNum(cx), fmtNum(cy)
	rows, err = r.batch([]string{"mouse", "move", X, Y}, []string{"wait", "ticks", "1"}, []string{"snapshot"},
		[]string{"mouse", "scroll", "1"}, []string{"wait", "ticks", "1"})
	if err != nil {
		return "", err
	}
	px, _ := num(rows[2], "pointer", "x")
	py, _ := num(rows[2], "pointer", "y")
	if math.Abs(px-cx) > 1 || math.Abs(py-cy) > 1 {
		return "", fmt.Errorf("mouse move %s %s left the pointer at %v %v", X, Y, px, py)
	}
	if target == nil {
		return "", warnf("%s has no occupied player slots; pointer moved to %s,%s", screen, X, Y)
	}
	path := filepath.Join(r.out, "inventory-refs.png")
	shot, err := r.call("screenshot", path, "--annotate")
	if err != nil {
		return "", err
	}
	r.artifact(path)
	labelled := false
	for _, row := range objects(shot, "annotations") {
		if str(row, "ref") == str(target, "ref") {
			labelled = true
		}
	}
	if !labelled {
		return "", fmt.Errorf("no label for %s in inventory capture", str(target, "ref"))
	}
	if _, err := r.call("hover", str(target, "ref")); err != nil {
		return "", err
	}
	// Check local click handling immediately, before a server that locks the
	// inventory can undo the move. Space clicks to avoid a double-click.
	rows, err = r.batch([]string{"click", str(target, "ref")}, []string{"snapshot"},
		[]string{"wait", "ticks", "6"}, []string{"mouse", "click", "left", X, Y}, []string{"wait", "ticks", "4"}, []string{"snapshot"})
	if err != nil {
		return "", err
	}
	picked := str(rows[1], "screen", "carried", "item")
	if after := get(rows[5], "screen", "carried"); after != nil {
		return "", fmt.Errorf("second click left %v on the cursor", str(rows[5], "screen", "carried", "item"))
	}
	if picked != item {
		return "", fmt.Errorf("%s: click on %s carried %q", screen, item, picked)
	}
	widgets := objects(open, "screen", "widgets")
	r.closeScreen()
	if len(widgets) > 0 {
		if _, err := r.refuse(r.own("inspect", str(widgets[0], "ref")), "Stale ref"); err != nil {
			return "", fmt.Errorf("widget ref after closing: %w", err)
		}
	}
	return fmt.Sprintf("%s, picked up and returned %s from %s at %s,%s", screen, item, str(target, "ref"), X, Y), nil
}

// closeScreen leaves any GUI so later checks start in play.
func (r *runner) closeScreen() {
	o, err := r.call("snapshot")
	if err != nil || o["screen"] == nil {
		return
	}
	r.batch([]string{"press", "Escape"}, []string{"wait", "ticks", "4"})
	if o, err := r.call("snapshot"); err == nil && o["screen"] != nil {
		r.record("close screen", time.Now(), fmt.Errorf("%v still open after Escape", o["screen"]))
	}
}

func (r *runner) entities() (string, error) {
	o, err := r.call("snapshot")
	if err != nil {
		return "", err
	}
	list := objects(o, "entities")
	if len(list) == 0 {
		return "", errors.New("no tracked entities near the player")
	}
	if omitted, _ := num(o, "entitiesOmitted"); omitted > 0 {
		r.rep.Notes = append(r.rep.Notes, fmt.Sprintf("%v entities omitted from snapshot", omitted))
	}
	var e object
	for _, c := range list {
		if c["visible"] == true {
			e = c
			break
		}
	}
	if e == nil {
		e = list[0]
	}
	ref, kind := str(e, "ref"), str(e, "type")
	detail, err := r.call("inspect", ref)
	if err != nil {
		return "", err
	}
	id, _ := num(detail, "id")
	if kind == "" || str(detail, "uuid") == "" || str(detail, "type") != kind {
		return "", fmt.Errorf("inspect %s: %s", ref, truncate(mustJSON(detail), 300))
	}
	found, err := r.call("wait", "entity", kind)
	if err != nil {
		return "", err
	}
	if str(found, "entity", "type") != kind {
		return "", fmt.Errorf("wait entity replied %s", truncate(mustJSON(found), 200))
	}
	path := filepath.Join(r.out, "entity.png")
	rows, err := r.batch([]string{"look-at", ref}, []string{"wait", "ticks", "4"},
		[]string{"snapshot"}, []string{"wait", "frame"}, []string{"screenshot", path})
	if err != nil {
		return "", err
	}
	var seen object
	for _, c := range objects(rows[2], "entities") {
		if str(c, "ref") == ref {
			seen = c
		}
	}
	if seen == nil {
		return "", fmt.Errorf("%s %s disappeared or changed ref after look-at", kind, ref)
	}
	r.artifact(path)
	shot, err := nonblank(path, 320, 180)
	if err != nil {
		return "", err
	}
	summary := fmt.Sprintf("%d tracked, aimed at %s %s #%.0f %.1fm visible=%v, %s", len(list), kind, ref, id,
		seen["distance"], seen["visible"], shot)
	if get(seen, "screen") == nil {
		return "", fmt.Errorf("after look-at %s is not on screen: %s", kind, truncate(mustJSON(seen), 200))
	}
	return summary, nil
}

// target inspects the crosshair target by ref.
func (r *runner) target() (string, error) {
	rows, err := r.batch([]string{"look", "0", "60"}, []string{"wait", "ticks", "3"}, []string{"snapshot"})
	if err != nil {
		return "", err
	}
	t := get(rows[2], "target")
	if t == nil {
		return "", warnf("nothing under the crosshair looking down")
	}
	ref := str(t, "ref")
	detail, err := r.call("inspect", ref)
	if err != nil {
		return "", err
	}
	if strings.HasPrefix(ref, "@b") && str(detail, "id") != str(t, "block") {
		return "", fmt.Errorf("target %s is %s but inspect says %s", ref, str(t, "block"), str(detail, "id"))
	}
	return fmt.Sprintf("%s %s", ref, truncate(mustJSON(t), 120)), nil
}

func (r *runner) reconnect() (string, error) {
	before, err := r.call("snapshot")
	if err != nil {
		return "", err
	}
	since, _ := cursor(before)
	if _, err := r.refuse(r.own("connect", r.server), "Disconnect"); err != nil {
		return "", fmt.Errorf("connect while connected: %w", err)
	}
	o, err := r.call("disconnect")
	if err != nil {
		return "", err
	}
	if o["menu"] != true || o["world"] != nil {
		if o, err = r.waitState("menu"); err != nil {
			return "", err
		}
	}
	if o["world"] != nil {
		return "", fmt.Errorf("still in %v after disconnect", o["world"])
	}
	if _, err := r.refuse(r.own("move", "forward", "2"), "Not in play"); err != nil {
		return "", fmt.Errorf("move after disconnect: %w", err)
	}
	if _, err := r.call("reconnect"); err != nil {
		return "", err
	}
	o, err = r.waitState("ready")
	if err != nil {
		return "", err
	}
	if str(o, "player", "name") != r.player || str(o, "world", "dimension") == "" {
		return "", fmt.Errorf("rejoined as %v in %v", get(o, "player", "name"), o["world"])
	}
	events, err := r.call("events", "--since", since)
	if err != nil {
		return "", err
	}
	var order []string
	for _, e := range objects(events, "events") {
		if t := str(e, "type"); t == "world_leave" || t == "world_join" {
			order = append(order, t)
		}
	}
	if !slices.Contains(order, "world_leave") || !slices.Contains(order, "world_join") {
		return "", fmt.Errorf("world events %v lack leave and join", order)
	}
	if dropped, _ := num(events, "dropped"); dropped > 0 {
		return "", warnf("%v events dropped; world events %v", dropped, order)
	}
	return fmt.Sprintf("world events %v", order), nil
}
