package main

import (
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"regexp"
	"runtime"
	"strings"
)

type release struct {
	toolVersion, minecraftVersion, versionSHA1, loaderVersion, loaderSHA1 string
	java                                                                  int
	loaderSize                                                            int64
}

func readRelease(project string) (release, error) {
	data := metadata
	if data == nil {
		var err error
		data, err = os.ReadFile(filepath.Join(project, "package.json"))
		if err != nil {
			return release{}, err
		}
	}
	return parseRelease(data)
}

func parseRelease(data []byte) (release, error) {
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
		return release{}, err
	}
	mc := pkg.Minecraft
	loader := mc.FabricLoader
	numeric := regexp.MustCompile(`^[0-9]+(\.[0-9]+)+$`)
	if !numeric.MatchString(pkg.Version) || !numeric.MatchString(mc.Version) || !numeric.MatchString(loader.Version) ||
		!sha1Pattern.MatchString(mc.SHA1) || !sha1Pattern.MatchString(loader.SHA1) || mc.Java <= 0 || loader.Size <= 0 {
		return release{}, errors.New("invalid release metadata in package.json")
	}
	return release{toolVersion: pkg.Version, minecraftVersion: mc.Version, versionSHA1: mc.SHA1, java: mc.Java,
		loaderVersion: loader.Version, loaderSHA1: loader.SHA1, loaderSize: loader.Size}, nil
}

// State stays writable across npx installs, upgrades and different working directories.
func stateHome() (string, error) {
	if dir := os.Getenv("AGENT_MINECRAFT_HOME"); dir != "" {
		if !filepath.IsAbs(dir) || strings.ContainsRune(dir, os.PathListSeparator) {
			return "", errors.New("AGENT_MINECRAFT_HOME must be absolute and contain no classpath separator")
		}
		return filepath.Clean(dir), nil
	}
	home, err := os.UserHomeDir()
	if err != nil {
		return "", err
	}
	return filepath.Join(home, ".agent-minecraft"), nil
}

func minecraftHome() (string, error) {
	if dir := os.Getenv("MINECRAFT_HOME"); dir != "" {
		if !filepath.IsAbs(dir) {
			return "", errors.New("MINECRAFT_HOME must be absolute")
		}
		return filepath.Clean(dir), nil
	}
	home, err := os.UserHomeDir()
	if err != nil {
		return "", err
	}
	switch runtime.GOOS {
	case "darwin":
		return filepath.Join(home, "Library", "Application Support", "minecraft"), nil
	case "windows":
		return filepath.Join(os.Getenv("APPDATA"), ".minecraft"), nil
	default:
		return filepath.Join(home, ".minecraft"), nil
	}
}

func (s *session) runtime(mode runtimeMode) (RuntimeFiles, error) {
	p, err := readRelease(s.root)
	if err != nil {
		return RuntimeFiles{}, err
	}
	shared, err := minecraftHome()
	if err != nil {
		return RuntimeFiles{}, err
	}
	return p.installRuntime(shared, filepath.Join(s.root, ".runtime"), mode)
}
