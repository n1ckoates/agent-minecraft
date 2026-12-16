package item

import (
	"encoding/json"
	"errors"
	"fmt"
	"math"
	"strconv"
	"strings"
)

// Errors returned by this package wrap one of these kinds, so callers can tell a model only the
// client can draw from a missing file or a bad argument. The message never repeats the kind.
var (
	ErrUnsupported = errors.New("unsupported")
	ErrNotFound    = errors.New("not found")
	ErrInvalid     = errors.New("invalid argument")
)

type kindError struct {
	kind error
	msg  string
}

func (e *kindError) Error() string { return e.msg }
func (e *kindError) Unwrap() error { return e.kind }

// failure carries an error up through the recursive resolvers, which mirror the original's
// exceptions; catch turns it back into a return value at each public boundary.
type failure struct{ err error }

func throw(kind error, format string, args ...any) {
	msg := fmt.Sprintf(format, args...)
	if kind == nil {
		panic(failure{errors.New(msg)})
	}
	panic(failure{&kindError{kind, msg}})
}

func must(err error) {
	if err != nil {
		panic(failure{err})
	}
}

// catch recovers a panic raised while resolving or drawing, including a malformed pack tripping a
// bounds check, and stores it in *err.
func catch(err *error) {
	r := recover()
	if r == nil {
		return
	}
	switch v := r.(type) {
	case failure:
		*err = v.err
	case error:
		*err = v
	default:
		*err = fmt.Errorf("%v", v)
	}
}

type object = map[string]any

func has(o object, key string) bool {
	_, ok := o[key]
	return ok
}

func brief(o object) string {
	if o == nil {
		return "null"
	}
	b, _ := json.Marshal(o)
	s := string(b)
	if len(s) < 160 {
		return s
	}
	return s[:157] + "..."
}

func str(o object, key string) string {
	if !has(o, key) {
		throw(ErrInvalid, "Missing '%s' in %s", key, brief(o))
	}
	return asString(o[key], key)
}

func asString(v any, what string) string {
	switch x := v.(type) {
	case string:
		return x
	case bool:
		return strconv.FormatBool(x)
	case json.Number:
		return x.String()
	case float64:
		return strconv.FormatFloat(x, 'f', -1, 64)
	}
	throw(ErrInvalid, "Expected a string for '%s', not %s", what, kindOf(v))
	return ""
}

func asNumber(v any, what string) float64 {
	switch x := v.(type) {
	case float64:
		return x
	case float32:
		return float64(x)
	case int:
		return float64(x)
	case int64:
		return float64(x)
	case json.Number:
		if f, err := x.Float64(); err == nil {
			return f
		}
	case string:
		if f, err := strconv.ParseFloat(strings.TrimSpace(x), 64); err == nil {
			return f
		}
	}
	throw(ErrInvalid, "Expected a number for '%s', not %s", what, kindOf(v))
	return 0
}

func kindOf(v any) string {
	switch v.(type) {
	case nil:
		return "null"
	case object:
		return "an object"
	case []any:
		return "an array"
	case string:
		return "a string"
	case bool:
		return "a boolean"
	}
	return fmt.Sprintf("%v", v)
}

func number(o object, key string, fallback float64) float64 {
	if !has(o, key) {
		return fallback
	}
	return asNumber(o[key], key)
}

// flag reads a boolean the way Gson does: true, or a string spelling true in any case.
func flag(o object, key string) bool {
	if !has(o, key) {
		return false
	}
	switch x := o[key].(type) {
	case bool:
		return x
	case string:
		return strings.EqualFold(x, "true")
	case float64, json.Number:
		return false
	}
	throw(ErrInvalid, "Expected a boolean for '%s', not %s", key, kindOf(o[key]))
	return false
}

// child is a nested object, or nil when the key is absent.
func child(o object, key string) object {
	v, ok := o[key]
	if !ok || v == nil {
		return nil
	}
	m, ok := v.(object)
	if !ok {
		throw(ErrInvalid, "Expected an object for '%s', not %s", key, kindOf(v))
	}
	return m
}

func array(o object, key string) []any {
	v, ok := o[key]
	if !ok || v == nil {
		return nil
	}
	a, ok := v.([]any)
	if !ok {
		throw(ErrInvalid, "Expected an array for '%s', not %s", key, kindOf(v))
	}
	return a
}

func asObject(v any, what string) object {
	m, ok := v.(object)
	if !ok {
		throw(ErrInvalid, "Expected an object in '%s', not %s", what, kindOf(v))
	}
	return m
}

func vector(v any, what string, size int) []float64 {
	a, ok := v.([]any)
	if !ok {
		throw(ErrInvalid, "Expected an array for '%s', not %s", what, kindOf(v))
	}
	if size > 0 && len(a) < size {
		throw(ErrInvalid, "Expected %d numbers in '%s', not %d", size, what, len(a))
	}
	out := make([]float64, len(a))
	for i, e := range a {
		out[i] = asNumber(e, what)
	}
	return out
}

// javaInt converts like Java's (int) cast: toward zero, saturating, with NaN as zero.
func javaInt(f float64) int {
	switch {
	case f != f:
		return 0
	case f >= math.MaxInt32:
		return math.MaxInt32
	case f <= math.MinInt32:
		return math.MinInt32
	}
	return int(f)
}

// javaRound is Java's Math.round: the nearest integer, halves upward.
func javaRound(f float64) int {
	return javaInt(math.Floor(f + .5))
}

func clamp(v, lo, hi float64) float64 {
	return math.Min(hi, math.Max(v, lo))
}

func clampInt(v, lo, hi int) int {
	return min(hi, max(v, lo))
}

// javaDouble formats like Java's Double.toString for the values item properties produce.
func javaDouble(v float64) string {
	if v == math.Trunc(v) && math.Abs(v) < 1e7 {
		return strconv.FormatFloat(v, 'f', 1, 64)
	}
	return strconv.FormatFloat(v, 'g', -1, 64)
}

func bare(id string) string {
	return strings.TrimPrefix(id, "minecraft:")
}
