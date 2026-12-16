package world

import (
	"bufio"
	"fmt"
	"io"
	"strings"
)

// ParseDefaults reads the block defaults file generated at build time, one
// "name=key=value,key=value" line per block whose default state has
// properties, into the map Bake takes. Blank lines and lines starting with #
// or ! are comments.
func ParseDefaults(r io.Reader) (map[string]string, error) {
	out := map[string]string{}
	scanner := bufio.NewScanner(r)
	for line := 1; scanner.Scan(); line++ {
		text := strings.TrimSpace(scanner.Text())
		if text == "" || text[0] == '#' || text[0] == '!' {
			continue
		}
		name, pairs, ok := strings.Cut(text, "=")
		if !ok || name == "" {
			return nil, fmt.Errorf("block defaults line %d: expected name=properties", line)
		}
		out[name] = pairs
	}
	if err := scanner.Err(); err != nil {
		return nil, err
	}
	return out, nil
}
