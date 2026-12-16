package minecraft

import (
	"errors"
	"os"
	"path/filepath"
	"runtime"
)

// Home returns the shared launcher directory: MINECRAFT_HOME when set,
// otherwise the official launcher's default for macOS or Linux.
func Home() (string, error) {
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
	if runtime.GOOS == "darwin" {
		return filepath.Join(home, "Library", "Application Support", "minecraft"), nil
	}
	return filepath.Join(home, ".minecraft"), nil
}
