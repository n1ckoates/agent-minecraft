package packcheck

import (
	"archive/zip"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"os"
	"regexp"
	"sort"
	"strings"
)

// maxFile bounds what one resource may expand to, so a hostile ZIP cannot exhaust memory.
const maxFile = 64 << 20

var (
	validNamespace = regexp.MustCompile(`^[a-z0-9_.-]+$`)
	validPath      = regexp.MustCompile(`^[a-z0-9_./-]+$`)
)

func isNamespace(s string) bool {
	return s != "." && s != ".." && validNamespace.MatchString(s)
}

// resourcePath is "assets/<ns>/<path>" for "ns:path", or "" when the client could not name or
// open it: an invalid identifier or an empty, "." or ".." segment.
func resourcePath(id string) string {
	ns, p, ok := strings.Cut(id, ":")
	if !ok || !isNamespace(ns) || !validPath.MatchString(p) {
		return ""
	}
	for _, part := range strings.Split(p, "/") {
		if part == "" || part == "." || part == ".." {
			return ""
		}
	}
	return "assets/" + ns + "/" + p
}

// layer is one resource pack: a directory or a ZIP, such as the client JAR.
type layer interface {
	// has is whether a regular file exists at a validated "assets/..." path.
	has(name string) bool
	// open returns the file at a validated "assets/..." path.
	open(name string) (io.ReadCloser, error)
	// walk calls found with each regular file's path below dir, relative to it.
	walk(dir string, found func(rel string)) error
	// namespaces lists the valid namespace directories under assets/.
	namespaces() ([]string, error)
	io.Closer
}

func openLayer(file string) (layer, error) {
	info, err := os.Stat(file)
	if err != nil {
		return nil, err
	}
	if info.IsDir() {
		root, err := os.OpenRoot(file)
		if err != nil {
			return nil, err
		}
		return dirLayer{root}, nil
	}
	if !info.Mode().IsRegular() {
		return nil, fmt.Errorf("%s is neither a directory nor a ZIP file", file)
	}
	r, err := zip.OpenReader(file)
	if err != nil {
		return nil, fmt.Errorf("%s: %w", file, err)
	}
	z := &zipLayer{r: r, files: map[string]*zip.File{}}
	for _, f := range r.File {
		if !strings.HasSuffix(f.Name, "/") {
			z.files[f.Name] = f
		}
	}
	return z, nil
}

// dirLayer reads through os.Root, so links cannot reach outside the pack. Listings skip links,
// like the client's directory packs.
type dirLayer struct{ root *os.Root }

func (d dirLayer) has(name string) bool {
	info, err := d.root.Stat(name)
	return err == nil && info.Mode().IsRegular()
}

func (d dirLayer) open(name string) (io.ReadCloser, error) { return d.root.Open(name) }

func (d dirLayer) walk(dir string, found func(string)) error {
	info, err := d.root.Lstat(dir)
	if err != nil || !info.IsDir() {
		return nil
	}
	return fs.WalkDir(d.root.FS(), dir, func(p string, e fs.DirEntry, err error) error {
		if err != nil {
			return err
		}
		if e.Type().IsRegular() {
			found(strings.TrimPrefix(p, dir+"/"))
		}
		return nil
	})
}

func (d dirLayer) namespaces() ([]string, error) {
	entries, err := fs.ReadDir(d.root.FS(), "assets")
	if errors.Is(err, fs.ErrNotExist) {
		return nil, nil
	}
	var found []string
	for _, e := range entries {
		if e.IsDir() && validNamespace.MatchString(e.Name()) {
			found = append(found, e.Name())
		}
	}
	return found, err
}

func (d dirLayer) Close() error { return d.root.Close() }

type zipLayer struct {
	r     *zip.ReadCloser
	files map[string]*zip.File
}

func (z *zipLayer) has(name string) bool { return z.files[name] != nil }

func (z *zipLayer) open(name string) (io.ReadCloser, error) {
	f := z.files[name]
	if f == nil {
		return nil, fs.ErrNotExist
	}
	return f.Open()
}

func (z *zipLayer) walk(dir string, found func(string)) error {
	for name := range z.files {
		if rel, ok := strings.CutPrefix(name, dir+"/"); ok {
			found(rel)
		}
	}
	return nil
}

func (z *zipLayer) namespaces() ([]string, error) {
	seen := map[string]bool{}
	for name := range z.files {
		rest, ok := strings.CutPrefix(name, "assets/")
		if ns, _, nested := strings.Cut(rest, "/"); ok && nested && isNamespace(ns) {
			seen[ns] = true
		}
	}
	found := make([]string, 0, len(seen))
	for ns := range seen {
		found = append(found, ns)
	}
	return found, nil
}

func (z *zipLayer) Close() error { return z.r.Close() }

// source layers the pack under test over the client JAR. Resources are named
// "namespace:folder/path.ext".
type source struct {
	pack, vanilla layer
}

// owner is the topmost layer holding a resource, or nil.
func (s *source) owner(id string) layer {
	name := resourcePath(id)
	if name == "" {
		return nil
	}
	for _, l := range []layer{s.pack, s.vanilla} {
		if l.has(name) {
			return l
		}
	}
	return nil
}

func (s *source) exists(id string) bool { return s.owner(id) != nil }

// inPack is whether the topmost copy comes from the pack under test rather than vanilla.
func (s *source) inPack(id string) bool { return s.owner(id) == s.pack }

// read returns the topmost copy, or nil when there is none.
func (s *source) read(id string) ([]byte, error) {
	l := s.owner(id)
	if l == nil {
		return nil, nil
	}
	f, err := l.open(resourcePath(id))
	if err != nil {
		return nil, fmt.Errorf("%s: %w", id, err)
	}
	defer f.Close()
	data, err := io.ReadAll(io.LimitReader(f, maxFile+1))
	if err != nil {
		return nil, fmt.Errorf("%s: %w", id, err)
	}
	if len(data) > maxFile {
		return nil, fmt.Errorf("%s: larger than %d MiB", id, maxFile>>20)
	}
	return data, nil
}

// head returns up to n leading bytes of the topmost copy, or nil when there is none.
func (s *source) head(id string, n int) ([]byte, error) {
	l := s.owner(id)
	if l == nil {
		return nil, nil
	}
	f, err := l.open(resourcePath(id))
	if err != nil {
		return nil, fmt.Errorf("%s: %w", id, err)
	}
	defer f.Close()
	data, err := io.ReadAll(io.LimitReader(f, int64(n)))
	if err != nil {
		return nil, fmt.Errorf("%s: %w", id, err)
	}
	return data, nil
}

// list returns every resource under assets/<ns>/<folder>/ ending in suffix, sorted. Paths the
// client could not name are skipped, as the client skips them.
func (s *source) list(folder, suffix string, packOnly bool) ([]string, error) {
	layers := []layer{s.pack}
	if !packOnly {
		layers = append(layers, s.vanilla)
	}
	found := map[string]bool{}
	for _, l := range layers {
		namespaces, err := l.namespaces()
		if err != nil {
			return nil, err
		}
		for _, ns := range namespaces {
			err := l.walk("assets/"+ns+"/"+folder, func(rel string) {
				id := ns + ":" + folder + "/" + rel
				if strings.HasSuffix(id, suffix) && resourcePath(id) != "" {
					found[id] = true
				}
			})
			if err != nil {
				return nil, err
			}
		}
	}
	ids := make([]string, 0, len(found))
	for id := range found {
		ids = append(ids, id)
	}
	sort.Strings(ids)
	return ids, nil
}
