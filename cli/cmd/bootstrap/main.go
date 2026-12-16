// Command bootstrap writes an ordered compile classpath for Gradle before the
// Java components exist. It reads ../package.json from its working directory,
// so run it from cli/. No game assets are downloaded.
//
//	bootstrap vanilla|mod OUTPUT
package main

import (
	"fmt"
	"os"
	"path/filepath"
	"strings"

	"github.com/n1ckoates/agent-minecraft/cli/internal/minecraft"
	"github.com/n1ckoates/agent-minecraft/cli/internal/version"
)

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
	mode := minecraft.ModCompile
	if args[0] == "vanilla" {
		mode = minecraft.Vanilla
	}
	root, err := filepath.Abs("..")
	if err != nil {
		return err
	}
	p, err := version.Read(filepath.Join(root, "package.json"))
	if err != nil {
		return err
	}
	shared, err := minecraft.Home()
	if err != nil {
		return err
	}
	rt, err := minecraft.Installer{Release: p, Launcher: shared, Private: filepath.Join(root, ".runtime")}.Install(mode)
	if err != nil {
		return err
	}
	return os.WriteFile(args[1], []byte(strings.Join(rt.Classpath, string(os.PathListSeparator))), 0644)
}
