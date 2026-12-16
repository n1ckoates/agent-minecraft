package render

import (
	"bytes"
	"encoding/json"
	"errors"
	"fmt"
	"io"
)

type jsonKind int

const (
	jsonNull jsonKind = iota
	jsonBool
	jsonNumber
	jsonString
	jsonArray
	jsonObject
)

// jsonValue keeps number text and key order, which views-file validation reports.
type jsonValue struct {
	kind  jsonKind
	text  string // number literal, string value, or "true"/"false"
	items []jsonValue
	keys  []string
	vals  map[string]jsonValue
}

func (v jsonValue) primitive() bool {
	return v.kind == jsonBool || v.kind == jsonNumber || v.kind == jsonString
}

func (v jsonValue) has(key string) bool { _, ok := v.vals[key]; return ok }

func parseJSON(data []byte) (jsonValue, error) {
	d := json.NewDecoder(bytes.NewReader(data))
	d.UseNumber()
	v, err := decodeValue(d)
	if err == io.EOF {
		err = io.ErrUnexpectedEOF
	}
	if err != nil {
		return v, err
	}
	if _, err := d.Token(); err != io.EOF {
		if err == nil {
			err = errors.New("unexpected data after the top-level value")
		}
		return v, err
	}
	return v, nil
}

func decodeValue(d *json.Decoder) (jsonValue, error) {
	t, err := d.Token()
	if err != nil {
		if err == io.EOF {
			err = io.ErrUnexpectedEOF
		}
		return jsonValue{}, err
	}
	return decodeToken(d, t)
}

func decodeToken(d *json.Decoder, t json.Token) (jsonValue, error) {
	switch t := t.(type) {
	case nil:
		return jsonValue{kind: jsonNull}, nil
	case bool:
		return jsonValue{kind: jsonBool, text: fmt.Sprint(t)}, nil
	case json.Number:
		return jsonValue{kind: jsonNumber, text: string(t)}, nil
	case string:
		return jsonValue{kind: jsonString, text: t}, nil
	case json.Delim:
		switch t {
		case '[':
			v := jsonValue{kind: jsonArray}
			for d.More() {
				item, err := decodeValue(d)
				if err != nil {
					return v, err
				}
				v.items = append(v.items, item)
			}
			_, err := d.Token()
			return v, err
		case '{':
			v := jsonValue{kind: jsonObject, vals: map[string]jsonValue{}}
			for d.More() {
				k, err := d.Token()
				if err != nil {
					return v, err
				}
				key, _ := k.(string)
				item, err := decodeValue(d)
				if err != nil {
					return v, err
				}
				if _, seen := v.vals[key]; !seen {
					v.keys = append(v.keys, key)
				}
				v.vals[key] = item
			}
			_, err := d.Token()
			return v, err
		}
	}
	return jsonValue{}, fmt.Errorf("unexpected %v", t)
}
