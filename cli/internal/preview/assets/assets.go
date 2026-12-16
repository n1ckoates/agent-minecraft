// Package assets looks up resource pack files in a single directory or zipped
// pack layered over the release client JAR.
package assets

import (
	"archive/zip"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"sync"
)

// ErrInvalidID marks a resource ID that is not a lowercase namespaced path.
var ErrInvalidID = errors.New("invalid resource ID")

var idPattern = regexp.MustCompile(`^[a-z0-9_.-]+:[a-z0-9._/-]+$`)

// ID qualifies value with the minecraft namespace when it has none and
// rejects IDs that are malformed or could leave their namespace directory.
func ID(value string) (string, error) {
	qualified := value
	if !strings.Contains(value, ":") {
		qualified = "minecraft:" + value
	}
	if !idPattern.MatchString(qualified) ||
		strings.Contains(qualified, "..") ||
		strings.Contains(qualified, ":/") ||
		strings.Contains(qualified, "//") {
		return "", fmt.Errorf("%w: %s", ErrInvalidID, value)
	}
	return qualified, nil
}

// Assets reads files from a pack before falling back to the client JAR.
// It is safe for concurrent use.
type Assets struct {
	vanilla   *archive
	pack      *archive
	directory string

	mu    sync.Mutex
	cache map[string]map[string]any
}

// Limit each individual resource, including the uncompressed bytes of a ZIP entry.
const maxResourceBytes = 64 << 20

func readResource(r io.Reader, key string) ([]byte, error) {
	data, err := io.ReadAll(io.LimitReader(r, maxResourceBytes+1))
	if err != nil {
		return nil, fmt.Errorf("%s: %w", key, err)
	}
	if len(data) > maxResourceBytes {
		return nil, fmt.Errorf("resource exceeds 64 MiB: %s", key)
	}
	return data, nil
}

type archive struct {
	reader  *zip.ReadCloser
	entries map[string]*zip.File
}

func openArchive(path string) (*archive, error) {
	reader, err := zip.OpenReader(path)
	if err != nil && !errors.Is(err, zip.ErrInsecurePath) {
		return nil, err
	}
	// Lookups only use validated keys, so unrelated unsafe names are harmless.
	entries := make(map[string]*zip.File, len(reader.File))
	for _, f := range reader.File {
		entries[f.Name] = f // the last duplicate wins, as in java.util.zip
	}
	return &archive{reader: reader, entries: entries}, nil
}

func (z *archive) read(key string) ([]byte, bool, error) {
	f := z.entries[key]
	if f == nil {
		return nil, false, nil
	}
	in, err := f.Open()
	if err != nil {
		return nil, true, fmt.Errorf("%s: %w", key, err)
	}
	defer in.Close()
	data, err := readResource(in, key)
	return data, true, err
}

// Open layers pack, a directory or ZIP file, over clientJar. Either may be
// empty, in which case only the other is consulted.
func Open(clientJar, pack string) (*Assets, error) {
	a := &Assets{cache: map[string]map[string]any{}}
	var packArchive bool
	if pack != "" {
		if info, err := os.Stat(pack); err == nil && info.IsDir() {
			abs, err := filepath.Abs(pack)
			if err != nil {
				return nil, err
			}
			if a.directory, err = filepath.EvalSymlinks(abs); err != nil {
				return nil, err
			}
		} else {
			packArchive = true
		}
	}
	if clientJar != "" {
		vanilla, err := openArchive(clientJar)
		if err != nil {
			return nil, err
		}
		a.vanilla = vanilla
	}
	if packArchive {
		archive, err := openArchive(pack)
		if err != nil {
			a.Close()
			return nil, err
		}
		a.pack = archive
	}
	return a, nil
}

// Close releases the open archives.
func (a *Assets) Close() error {
	var errs []error
	if a.pack != nil {
		errs = append(errs, a.pack.reader.Close())
		a.pack = nil
	}
	if a.vanilla != nil {
		errs = append(errs, a.vanilla.reader.Close())
		a.vanilla = nil
	}
	return errors.Join(errs...)
}

// Read returns assets/<namespace>/<kind>/<path><ext> for the resource ID name,
// or nil and no error when neither the pack nor the client has it.
func (a *Assets) Read(kind, name, ext string) ([]byte, error) {
	id, err := ID(name)
	if err != nil {
		return nil, err
	}
	namespace, path, _ := strings.Cut(id, ":")
	key := "assets/" + namespace + "/" + kind + "/" + path + ext
	if a.directory != "" {
		file := filepath.Join(a.directory, filepath.FromSlash(key))
		if info, err := os.Stat(file); err == nil && info.Mode().IsRegular() {
			real, err := filepath.EvalSymlinks(file)
			if err != nil {
				return nil, err
			}
			if !within(a.directory, real) {
				return nil, fmt.Errorf("asset outside pack: %s", file)
			}
			in, err := os.Open(real)
			if err != nil {
				return nil, err
			}
			defer in.Close()
			return readResource(in, key)
		}
	}
	for _, z := range []*archive{a.pack, a.vanilla} {
		if z == nil {
			continue
		}
		if data, found, err := z.read(key); found || err != nil {
			return data, err
		}
	}
	return nil, nil
}

func within(root, path string) bool {
	rel, err := filepath.Rel(root, path)
	return err == nil && rel != ".." && !strings.HasPrefix(rel, ".."+string(filepath.Separator)) && !filepath.IsAbs(rel)
}

// JSON decodes the object stored at kind/name.json, or returns nil and no
// error when it is missing. Results, including absences, are cached; callers
// must not modify the returned map.
func (a *Assets) JSON(kind, name string) (map[string]any, error) {
	id, err := ID(name)
	if err != nil {
		return nil, err
	}
	key := kind + "/" + id
	a.mu.Lock()
	known, ok := a.cache[key]
	a.mu.Unlock()
	if ok {
		return known, nil
	}
	data, err := a.Read(kind, name, ".json")
	if err != nil {
		return nil, err
	}
	var object map[string]any
	if data != nil {
		if err := json.Unmarshal(data, &object); err != nil {
			return nil, fmt.Errorf("invalid JSON in %s: %w", key, err)
		}
		if object == nil {
			return nil, fmt.Errorf("invalid JSON in %s: not an object", key)
		}
	}
	a.mu.Lock()
	a.cache[key] = object
	a.mu.Unlock()
	return object, nil
}
