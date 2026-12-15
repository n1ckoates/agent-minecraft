package main

import (
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"regexp"
	"runtime"
	"strconv"
	"strings"
)

// The checked-in file contains plain ASCII key=value pairs, also consumed by Gradle.
type release struct {
	minecraftVersion, versionSHA1, loaderVersion, loaderSHA1 string
	java                                                     int
	loaderSize                                               int64
}

func readRelease(project string) (release, error) {
	raw, err := os.ReadFile(filepath.Join(project, "minecraft.properties"))
	if err != nil {
		return release{}, err
	}
	values := map[string]string{}
	for _, line := range strings.Split(string(raw), "\n") {
		line = strings.TrimSpace(line)
		if line == "" || strings.HasPrefix(line, "#") {
			continue
		}
		key, value, ok := strings.Cut(line, "=")
		key, value = strings.TrimSpace(key), strings.TrimSpace(value)
		if !ok || key == "" || value == "" || values[key] != "" {
			return release{}, fmt.Errorf("invalid or duplicate minecraft.properties entry %q", key)
		}
		values[key] = value
	}
	pins := release{minecraftVersion: values["minecraft.version"], versionSHA1: values["minecraft.sha1"], loaderVersion: values["fabric.loader.version"], loaderSHA1: values["fabric.loader.sha1"]}
	pins.java, err = strconv.Atoi(values["java.version"])
	if err != nil || pins.java < 1 {
		return release{}, errors.New("invalid java.version in minecraft.properties")
	}
	pins.loaderSize, err = strconv.ParseInt(values["fabric.loader.size"], 10, 64)
	if err != nil || pins.loaderSize < 1 {
		return release{}, errors.New("invalid fabric.loader.size in minecraft.properties")
	}
	numeric := regexp.MustCompile(`^[0-9]+(\.[0-9]+)+$`)
	if !numeric.MatchString(pins.minecraftVersion) || !numeric.MatchString(pins.loaderVersion) || !sha1Pattern.MatchString(pins.versionSHA1) || !sha1Pattern.MatchString(pins.loaderSHA1) {
		return release{}, errors.New("invalid version or checksum in minecraft.properties")
	}
	return pins, nil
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

func (s *session) runtime() (RuntimeFiles, error) {
	p, err := readRelease(s.root)
	if err != nil {
		return RuntimeFiles{}, err
	}
	shared, err := minecraftHome()
	if err != nil {
		return RuntimeFiles{}, err
	}
	return p.installRuntime(shared, filepath.Join(s.root, ".runtime"))
}
