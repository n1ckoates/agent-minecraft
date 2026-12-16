package saves

import (
	"bytes"
	"compress/gzip"
	"compress/zlib"
	"encoding/binary"
	"os"
	"testing"
)

// A minimal NBT writer for test fixtures.

type compound []field

type field struct {
	name  string
	value any
}

type list struct {
	kind  byte
	items []any
}

func tagID(v any) byte {
	switch v.(type) {
	case int8:
		return 1
	case int32:
		return 3
	case float64:
		return 6
	case []byte:
		return 7
	case string:
		return 8
	case list:
		return 9
	case compound:
		return 10
	case []int32:
		return 11
	case []int64:
		return 12
	}
	panic("unsupported NBT value")
}

func writeString(b *bytes.Buffer, s string) {
	binary.Write(b, binary.BigEndian, uint16(len(s)))
	b.WriteString(s)
}

func writePayload(b *bytes.Buffer, v any) {
	switch v := v.(type) {
	case int8, int32, float64:
		binary.Write(b, binary.BigEndian, v)
	case []byte:
		binary.Write(b, binary.BigEndian, int32(len(v)))
		b.Write(v)
	case string:
		writeString(b, v)
	case list:
		b.WriteByte(v.kind)
		binary.Write(b, binary.BigEndian, int32(len(v.items)))
		for _, item := range v.items {
			writePayload(b, item)
		}
	case compound:
		for _, f := range v {
			b.WriteByte(tagID(f.value))
			writeString(b, f.name)
			writePayload(b, f.value)
		}
		b.WriteByte(0)
	case []int32:
		binary.Write(b, binary.BigEndian, int32(len(v)))
		binary.Write(b, binary.BigEndian, v)
	case []int64:
		binary.Write(b, binary.BigEndian, int32(len(v)))
		binary.Write(b, binary.BigEndian, v)
	}
}

func encodeNBT(root compound) []byte {
	var b bytes.Buffer
	b.WriteByte(10)
	writeString(&b, "")
	writePayload(&b, root)
	return b.Bytes()
}

func writeGzipNBT(t *testing.T, path string, root compound) {
	t.Helper()
	var b bytes.Buffer
	w := gzip.NewWriter(&b)
	w.Write(encodeNBT(root))
	w.Close()
	if err := os.WriteFile(path, b.Bytes(), 0o644); err != nil {
		t.Fatal(err)
	}
}

// writeRegion stores zlib-compressed chunks keyed by their index within the region.
func writeRegion(t *testing.T, path string, chunks map[int]compound) {
	t.Helper()
	file := make([]byte, 8192)
	for index, chunk := range chunks {
		var z bytes.Buffer
		w := zlib.NewWriter(&z)
		w.Write(encodeNBT(chunk))
		w.Close()
		sector := len(file) / 4096
		sectors := (z.Len() + 5 + 4095) / 4096
		binary.BigEndian.PutUint32(file[index*4:], uint32(sector<<8|sectors))
		body := make([]byte, sectors*4096)
		binary.BigEndian.PutUint32(body, uint32(z.Len()+1))
		body[4] = 2
		copy(body[5:], z.Bytes())
		file = append(file, body...)
	}
	if err := os.WriteFile(path, file, 0o644); err != nil {
		t.Fatal(err)
	}
}
