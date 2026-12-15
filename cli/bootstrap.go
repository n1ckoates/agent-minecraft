//go:build !embedded

package main

import (
	"fmt"
	"os"
	"path/filepath"
	"strings"
)

// Only Gradle uses the bootstrap binary. It resolves the ordered compile
// classpaths before the Java components exist. No game assets are required.
var metadata, modJar, previewJar []byte

func main() {
	if err := bootstrap(os.Args[1:]); err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
}

func bootstrap(args []string) error {
	if len(args) != 2 || (args[0] != "vanilla" && args[0] != "mod") {
		return fmt.Errorf("use ./gradlew installDist to build the complete CLI")
	}
	mode := compileMod
	if args[0] == "vanilla" {
		mode = vanilla
	}
	root, err := filepath.Abs("..")
	if err != nil {
		return err
	}
	rt, err := newSession(root, "").runtime(mode)
	if err != nil {
		return err
	}
	return os.WriteFile(args[1], []byte(strings.Join(rt.Classpath, string(os.PathListSeparator))), 0644)
}
