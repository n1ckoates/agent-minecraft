// Package version reads the release pins in package.json: the tool version and
// the exact Minecraft, Fabric Loader and Java versions it targets.
package version

import (
	"encoding/json"
	"errors"
	"os"
	"regexp"
)

// Release holds the pins that every component must agree on.
type Release struct {
	Tool             string
	Minecraft        string
	MinecraftSHA1    string // SHA-1 of the version JSON published by Mojang
	FabricLoader     string
	FabricLoaderSHA1 string
	FabricLoaderSize int64
	Java             int
}

// SHA1 matches a lowercase hexadecimal SHA-1 digest.
var SHA1 = regexp.MustCompile(`^[0-9a-f]{40}$`)

var numeric = regexp.MustCompile(`^[0-9]+(\.[0-9]+)+$`)

// Read parses the package.json at path.
func Read(path string) (Release, error) {
	data, err := os.ReadFile(path)
	if err != nil {
		return Release{}, err
	}
	return Parse(data)
}

// Parse validates package.json contents. Every value later becomes part of a
// URL or file name, so anything unexpected is rejected.
func Parse(data []byte) (Release, error) {
	var pkg struct {
		Version   string
		Minecraft struct {
			Version, SHA1 string
			Java          int
			FabricLoader  struct {
				Version, SHA1 string
				Size          int64
			}
		}
	}
	if err := json.Unmarshal(data, &pkg); err != nil {
		return Release{}, err
	}
	mc := pkg.Minecraft
	loader := mc.FabricLoader
	if !numeric.MatchString(pkg.Version) || !numeric.MatchString(mc.Version) || !numeric.MatchString(loader.Version) ||
		!SHA1.MatchString(mc.SHA1) || !SHA1.MatchString(loader.SHA1) || mc.Java <= 0 || loader.Size <= 0 {
		return Release{}, errors.New("invalid release metadata in package.json")
	}
	return Release{Tool: pkg.Version, Minecraft: mc.Version, MinecraftSHA1: mc.SHA1, Java: mc.Java,
		FabricLoader: loader.Version, FabricLoaderSHA1: loader.SHA1, FabricLoaderSize: loader.Size}, nil
}
