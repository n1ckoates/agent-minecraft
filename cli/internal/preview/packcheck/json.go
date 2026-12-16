package packcheck

import (
	"bytes"
	"encoding/json"
	"errors"
	"io"
	"math"
	"math/big"
	"strconv"
	"strings"
)

type kind int

const (
	jsonNull kind = iota
	jsonBool
	jsonNumber
	jsonString
	jsonArray
	jsonObject
)

// value is a JSON tree that keeps object key order, as the client's Gson trees do. A repeated
// key keeps its first position and its last value.
type value struct {
	kind   kind
	text   string // string contents, number literal, or "true"/"false"
	items  []*value
	keys   []string
	fields map[string]*value
}

// parseJSON reads one strict JSON document, as the client's StrictJsonParser does for items and
// blockstates.
func parseJSON(data []byte) (*value, error) {
	dec := json.NewDecoder(bytes.NewReader(data))
	dec.UseNumber()
	v, err := decodeValue(dec)
	if err != nil {
		if errors.Is(err, io.EOF) {
			return nil, errors.New("unexpected end of input")
		}
		return nil, err
	}
	if _, err := dec.Token(); err != io.EOF {
		return nil, errors.New("did not consume the entire document")
	}
	return v, nil
}

func decodeValue(dec *json.Decoder) (*value, error) {
	tok, err := dec.Token()
	if err != nil {
		return nil, err
	}
	switch t := tok.(type) {
	case nil:
		return &value{kind: jsonNull}, nil
	case bool:
		return &value{kind: jsonBool, text: strconv.FormatBool(t)}, nil
	case json.Number:
		return &value{kind: jsonNumber, text: t.String()}, nil
	case string:
		return &value{kind: jsonString, text: t}, nil
	case json.Delim:
		switch t {
		case '[':
			v := &value{kind: jsonArray}
			for dec.More() {
				item, err := decodeValue(dec)
				if err != nil {
					return nil, err
				}
				v.items = append(v.items, item)
			}
			_, err := dec.Token()
			return v, err
		case '{':
			v := &value{kind: jsonObject, fields: map[string]*value{}}
			for dec.More() {
				key, err := dec.Token()
				if err != nil {
					return nil, err
				}
				name, ok := key.(string)
				if !ok {
					return nil, errors.New("expected an object key")
				}
				item, err := decodeValue(dec)
				if err != nil {
					return nil, err
				}
				if _, seen := v.fields[name]; !seen {
					v.keys = append(v.keys, name)
				}
				v.fields[name] = item
			}
			_, err := dec.Token()
			return v, err
		}
	}
	return nil, errors.New("unexpected JSON token")
}

func (v *value) isObject() bool    { return v != nil && v.kind == jsonObject }
func (v *value) isArray() bool     { return v != nil && v.kind == jsonArray }
func (v *value) isNull() bool      { return v != nil && v.kind == jsonNull }
func (v *value) isString() bool    { return v != nil && v.kind == jsonString }
func (v *value) isNumber() bool    { return v != nil && v.kind == jsonNumber }
func (v *value) isBool() bool      { return v != nil && v.kind == jsonBool }
func (v *value) isPrimitive() bool { return v.isString() || v.isNumber() || v.isBool() }

// get returns a field, or nil when the field is absent. A JSON null is a value.
func (v *value) get(key string) *value {
	if !v.isObject() {
		return nil
	}
	return v.fields[key]
}

func (v *value) has(key string) bool { return v.get(key) != nil }

// float is the number's value, infinite when out of range, as Double.parseDouble gives.
func (v *value) float() float64 {
	f, _ := strconv.ParseFloat(v.text, 64)
	return f
}

// integral is whether a number has no fractional part. Infinity counts, as in Java.
func (v *value) integral() bool {
	f := v.float()
	return f == math.RoundToEven(f)
}

// int truncates the number to 32 bits the way Gson's lazily parsed numbers do.
func (v *value) int() int {
	if n, err := strconv.ParseInt(v.text, 10, 32); err == nil {
		return int(n)
	}
	if n, err := strconv.ParseInt(v.text, 10, 64); err == nil {
		return int(int32(n))
	}
	r, ok := new(big.Rat).SetString(v.text)
	if !ok {
		return 0
	}
	whole := new(big.Int).Quo(r.Num(), r.Denom())
	low := whole.Mod(whole, new(big.Int).Lsh(big.NewInt(1), 32))
	return int(int32(uint32(low.Uint64())))
}

// String is the compact form Gson prints for a JSON element.
func (v *value) String() string {
	var b strings.Builder
	v.write(&b)
	return b.String()
}

func (v *value) write(b *strings.Builder) {
	switch v.kind {
	case jsonNull:
		b.WriteString("null")
	case jsonBool, jsonNumber:
		b.WriteString(v.text)
	case jsonString:
		quote(b, v.text)
	case jsonArray:
		b.WriteByte('[')
		for i, item := range v.items {
			if i > 0 {
				b.WriteByte(',')
			}
			item.write(b)
		}
		b.WriteByte(']')
	case jsonObject:
		b.WriteByte('{')
		for i, key := range v.keys {
			if i > 0 {
				b.WriteByte(',')
			}
			quote(b, key)
			b.WriteByte(':')
			v.fields[key].write(b)
		}
		b.WriteByte('}')
	}
}

// quote escapes like Gson's JsonWriter without HTML escaping.
func quote(b *strings.Builder, s string) {
	b.WriteByte('"')
	for _, r := range s {
		switch r {
		case '"':
			b.WriteString(`\"`)
		case '\\':
			b.WriteString(`\\`)
		case '\t':
			b.WriteString(`\t`)
		case '\b':
			b.WriteString(`\b`)
		case '\n':
			b.WriteString(`\n`)
		case '\r':
			b.WriteString(`\r`)
		case '\f':
			b.WriteString(`\f`)
		case ' ', ' ':
			b.WriteString(`\u` + strconv.FormatInt(int64(r), 16))
		default:
			if r < 0x20 {
				b.WriteString(`\u00`)
				b.WriteByte("0123456789abcdef"[r>>4])
				b.WriteByte("0123456789abcdef"[r&0xf])
			} else {
				b.WriteRune(r)
			}
		}
	}
	b.WriteByte('"')
}
