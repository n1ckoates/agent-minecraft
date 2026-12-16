package world

import (
	"bytes"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"math"
	"strconv"
	"strings"
)

// The baker reads JSON in document order because variant selection and quad
// order depend on it. Values follow Gson's element accessors, which the
// original baker used: scalars convert between strings, numbers and booleans,
// and a one-element array stands for its element.

// bakeObject is a JSON object that remembers key order. A repeated key keeps
// its first position and its last value.
type bakeObject struct {
	keys   []string
	values map[string]any
}

// bakeNull is an explicit JSON null, which differs from an absent key.
type bakeNull struct{}

func (o *bakeObject) get(key string) any {
	if o == nil {
		return nil
	}
	return o.values[key]
}

func (o *bakeObject) has(key string) bool {
	if o == nil {
		return false
	}
	_, ok := o.values[key]
	return ok
}

func bakeDecode(data []byte) (any, error) {
	decoder := json.NewDecoder(bytes.NewReader(data))
	decoder.UseNumber()
	value, err := bakeDecodeValue(decoder)
	if err != nil {
		return nil, err
	}
	if _, err := decoder.Token(); !errors.Is(err, io.EOF) {
		return nil, errors.New("did not consume the entire document")
	}
	return value, nil
}

func bakeDecodeValue(decoder *json.Decoder) (any, error) {
	token, err := decoder.Token()
	if err != nil {
		if errors.Is(err, io.EOF) {
			return nil, io.ErrUnexpectedEOF
		}
		return nil, err
	}
	switch t := token.(type) {
	case json.Delim:
		switch t {
		case '{':
			object := &bakeObject{values: map[string]any{}}
			for decoder.More() {
				key, err := decoder.Token()
				if err != nil {
					return nil, err
				}
				name := key.(string)
				value, err := bakeDecodeValue(decoder)
				if err != nil {
					return nil, err
				}
				if _, seen := object.values[name]; !seen {
					object.keys = append(object.keys, name)
				}
				object.values[name] = value
			}
			_, err := decoder.Token()
			return object, err
		case '[':
			list := []any{}
			for decoder.More() {
				value, err := bakeDecodeValue(decoder)
				if err != nil {
					return nil, err
				}
				list = append(list, value)
			}
			_, err := decoder.Token()
			return list, err
		}
		return nil, fmt.Errorf("unexpected %v", t)
	case nil:
		return bakeNull{}, nil
	default:
		return t, nil
	}
}

// bakeFault is a malformed model or state. Bake reports it with the state.
type bakeFault struct{ message string }

func bakeFail(format string, args ...any) {
	panic(bakeFault{fmt.Sprintf(format, args...)})
}

// bakeIOFault carries an error reading assets out of the bake unchanged.
type bakeIOFault struct{ err error }

func bakeKind(value any) string {
	switch value.(type) {
	case nil:
		return "nothing"
	case bakeNull:
		return "null"
	case *bakeObject:
		return "an object"
	case []any:
		return "an array"
	case string:
		return "a string"
	case json.Number:
		return "a number"
	case bool:
		return "a boolean"
	}
	return fmt.Sprintf("%T", value)
}

// bakeScalar returns a one-element array's element.
func bakeScalar(value any) any {
	if list, ok := value.([]any); ok && len(list) == 1 {
		return bakeScalar(list[0])
	}
	return value
}

func bakeString(value any) string {
	switch v := bakeScalar(value).(type) {
	case string:
		return v
	case json.Number:
		return v.String()
	case bool:
		return strconv.FormatBool(v)
	}
	bakeFail("expected a string, not %s", bakeKind(value))
	return ""
}

func bakeDouble(value any) float64 {
	switch v := bakeScalar(value).(type) {
	case json.Number:
		f, err := strconv.ParseFloat(v.String(), 64)
		if err == nil || errors.Is(err, strconv.ErrRange) {
			return f
		}
	case string:
		f, err := strconv.ParseFloat(strings.TrimSpace(v), 64)
		if err == nil || errors.Is(err, strconv.ErrRange) {
			return f
		}
		bakeFail("expected a number, not %q", v)
	}
	bakeFail("expected a number, not %s", bakeKind(value))
	return 0
}

func bakeInt(value any) int {
	switch v := bakeScalar(value).(type) {
	case json.Number:
		text := v.String()
		if n, err := strconv.ParseInt(text, 10, 32); err == nil {
			return int(n)
		}
		if n, err := strconv.ParseInt(text, 10, 64); err == nil {
			return int(int32(n))
		}
		f, err := strconv.ParseFloat(text, 64)
		if err == nil || errors.Is(err, strconv.ErrRange) {
			return bakeTruncate(f)
		}
	case string:
		n, err := strconv.ParseInt(v, 10, 32)
		if err == nil {
			return int(n)
		}
		bakeFail("expected an integer, not %q", v)
	}
	bakeFail("expected an integer, not %s", bakeKind(value))
	return 0
}

// bakeTruncate is Java's (int) cast of a double.
func bakeTruncate(f float64) int {
	switch {
	case math.IsNaN(f):
		return 0
	case f >= math.MaxInt32:
		return math.MaxInt32
	case f <= math.MinInt32:
		return math.MinInt32
	}
	return int(f)
}

func bakeBool(value any) bool {
	switch v := bakeScalar(value).(type) {
	case bool:
		return v
	case string:
		return strings.EqualFold(v, "true")
	case json.Number:
		return false
	}
	bakeFail("expected a boolean, not %s", bakeKind(value))
	return false
}

func bakeObjectOf(value any) *bakeObject {
	object, ok := value.(*bakeObject)
	if !ok {
		bakeFail("expected an object, not %s", bakeKind(value))
	}
	return object
}

func bakeArrayOf(value any) []any {
	list, ok := value.([]any)
	if !ok {
		bakeFail("expected an array, not %s", bakeKind(value))
	}
	return list
}

// Field accessors with Gson's defaults for absent keys.

func bakeNumber(o *bakeObject, key string) float64 {
	if !o.has(key) {
		return 0
	}
	return bakeDouble(o.get(key))
}

func bakeFlag(o *bakeObject, key string, fallback bool) bool {
	if !o.has(key) {
		return fallback
	}
	return bakeBool(o.get(key))
}

func bakeNumbers(value any) []float64 {
	list := bakeArrayOf(value)
	out := make([]float64, len(list))
	for i, item := range list {
		out[i] = bakeDouble(item)
	}
	return out
}

// bakeSprite is a texture reference, plain or {"sprite": ...}.
func bakeSprite(value any) string {
	if object, ok := value.(*bakeObject); ok {
		if !object.has("sprite") {
			bakeFail("texture reference has no sprite")
		}
		return bakeString(object.get("sprite"))
	}
	return bakeString(value)
}
