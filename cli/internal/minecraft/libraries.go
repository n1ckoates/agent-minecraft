package minecraft

import (
	"fmt"
	"path/filepath"
	"strings"
)

// artifactKey is the group, artifact and classifier: what must be unique on the classpath.
func artifactKey(name string) string {
	parts := strings.Split(name, ":")
	if len(parts) < 2 {
		return name
	}
	key := parts[0] + ":" + parts[1]
	if len(parts) > 3 {
		key += ":" + parts[3]
	}
	return key
}

func mavenPath(name string) (string, error) {
	parts := strings.Split(name, ":")
	if len(parts) < 3 || len(parts) > 4 {
		return "", fmt.Errorf("bad Maven name %s", name)
	}
	file := parts[1] + "-" + parts[2]
	if len(parts) == 4 {
		file += "-" + parts[3]
	}
	return strings.ReplaceAll(parts[0], ".", "/") + "/" + parts[1] + "/" + parts[2] + "/" + file + ".jar", nil
}

// inside resolves a path from metadata, refusing any that leaves the root.
func inside(root, relative string) (string, error) {
	root = filepath.Clean(root)
	if relative == "" || filepath.IsAbs(relative) {
		return "", fmt.Errorf("path escapes %s: %s", root, relative)
	}
	path := filepath.Join(root, relative)
	if path == root || !strings.HasPrefix(path, root+string(filepath.Separator)) {
		return "", fmt.Errorf("path escapes %s: %s", root, relative)
	}
	return path, nil
}

// fabricLibrary pins Fabric Loader itself to package.json. Fabric publishes
// hashes for its other libraries.
func (in Installer) fabricLibrary(root string, library fabricLibraryJSON) (item, error) {
	relative, err := mavenPath(library.Name)
	if err != nil {
		return item{}, err
	}
	path, err := inside(root, relative)
	if err != nil {
		return item{}, err
	}
	url := library.URL + relative
	p := in.Release
	if library.Name == "net.fabricmc:fabric-loader:"+p.FabricLoader {
		return newItem(path, url, p.FabricLoaderSHA1, p.FabricLoaderSize)
	}
	if library.SHA1 == nil || library.Size == nil {
		return item{}, fmt.Errorf("no published hash for %s", library.Name)
	}
	return newItem(path, url, *library.SHA1, *library.Size)
}

func downloadItem(path string, download *download, what string) (item, error) {
	if download == nil || download.URL == "" || download.SHA1 == "" || download.Size == nil {
		return item{}, fmt.Errorf("incomplete download metadata for %s", what)
	}
	return newItem(path, download.URL, download.SHA1, *download.Size)
}
