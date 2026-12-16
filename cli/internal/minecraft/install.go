// Package minecraft resolves the pinned Minecraft client and Fabric Loader into
// the shared launcher directory and returns the ordered classpath to run them.
//
// Only published artifacts go into the launcher directory, and existing files
// there are verified but never replaced. The lock, Fabric profile, revised
// metadata and extracted natives belong to the tool's private directory.
// Other installs, including the official launcher, may run concurrently.
package minecraft

import (
	"context"
	"errors"
	"fmt"
	"net/http"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"sync"
	"syscall"

	"github.com/n1ckoates/agent-minecraft/cli/internal/version"
)

const knotMainClass = "net.fabricmc.loader.impl.launch.knot.KnotClient"

// Mode selects what Install resolves and therefore which classpath it returns.
// Every classpath ends with the client JAR, which is also where Knot looks for the game.
type Mode int

const (
	// Vanilla resolves the vanilla libraries and client JAR for offline
	// previews. No Fabric files, game assets or natives.
	Vanilla Mode = iota
	// ModCompile resolves Fabric Loader, its libraries and the vanilla
	// libraries and client JAR to compile the mod. No game assets or natives.
	ModCompile
	// FullClient resolves everything needed to launch the client with Fabric,
	// including game assets, natives and JVM arguments.
	FullClient
	// Resources resolves just the client JAR for native preview commands.
	Resources
)

// Runtime describes a resolved installation. Launch MainClass with JVMArgs and
// Classpath. Only FullClient fills JVMArgs, Assets, AssetIndex and MainClass.
type Runtime struct {
	JVMArgs          []string
	Classpath        []string // ordered, Fabric before vanilla, ending with ClientJar
	ClientJar        string   // the vanilla client JAR, including its bundled resources
	Assets           string
	AssetIndex       string
	MainClass        string
	MinecraftVersion string
}

// Installer resolves Release into a shared launcher directory.
type Installer struct {
	Release  version.Release
	Launcher string // shared launcher directory, see Home
	Private  string // tool-owned directory for the lock, Fabric profile, natives and revised metadata
}

var installMu sync.Mutex

// Install verifies or downloads the files for mode and returns the runtime.
func (in Installer) Install(mode Mode) (Runtime, error) {
	if !filepath.IsAbs(in.Launcher) || strings.ContainsRune(in.Launcher, os.PathListSeparator) {
		return Runtime{}, fmt.Errorf("invalid Minecraft directory %q", in.Launcher)
	}
	installMu.Lock()
	defer installMu.Unlock()
	if !filepath.IsAbs(in.Private) {
		return Runtime{}, fmt.Errorf("runtime root must be absolute: %s", in.Private)
	}
	in.Private = filepath.Clean(in.Private)
	if err := os.MkdirAll(in.Private, 0o755); err != nil {
		return Runtime{}, err
	}
	lock, err := os.OpenFile(filepath.Join(in.Private, ".lock"), os.O_CREATE|os.O_WRONLY, 0o644)
	if err != nil {
		return Runtime{}, err
	}
	defer lock.Close()
	if err := syscall.Flock(int(lock.Fd()), syscall.LOCK_EX); err != nil {
		return Runtime{}, fmt.Errorf("lock %s: %w", lock.Name(), err)
	}
	defer syscall.Flock(int(lock.Fd()), syscall.LOCK_UN)
	return in.install(context.Background(), newHTTPClient(), osName(runtime.GOOS), archName(runtime.GOARCH), mode)
}

func (in Installer) install(ctx context.Context, client *http.Client, goos, arch string, mode Mode) (Runtime, error) {
	p, shared, root := in.Release, in.Launcher, in.Private
	assets := filepath.Join(shared, "assets")
	versionDir := filepath.Join(shared, "versions", p.Minecraft)
	libsDir := filepath.Join(shared, "libraries")

	game, err := in.versionMetadata(ctx, client, versionDir)
	if err != nil {
		return Runtime{}, err
	}
	var profile profileJSON
	if mode == Resources {
		game.Libraries = nil
	}
	if mode == ModCompile || mode == FullClient {
		if profile, err = in.fabricProfile(ctx, client); err != nil {
			return Runtime{}, err
		}
	}
	var gameAssets, assetIndex string
	var objects []item
	if mode == FullClient {
		assetIndex = game.AssetIndex.ID
		if assetIndex == "" {
			return Runtime{}, errors.New("version JSON has no asset index")
		}
		indexPath, err := inside(filepath.Join(assets, "indexes"), assetIndex+".json")
		if err != nil {
			return Runtime{}, err
		}
		indexItem, err := downloadItem(indexPath, &game.AssetIndex.download, "asset index")
		if err != nil {
			return Runtime{}, err
		}
		gameAssets, indexPath, err = resolveIndex(ctx, client, indexItem, assets, root)
		if err != nil {
			return Runtime{}, err
		}
		var index assetIndexJSON
		if err := readJSON(indexPath, &index); err != nil {
			return Runtime{}, err
		}
		objects, err = assetObjects(assets, index)
		if err != nil {
			return Runtime{}, err
		}
	}
	// Fabric first, so that its version wins if vanilla ever ships the same artifact.
	var libraries []item
	seen := map[string]bool{}
	add := func(name string, library item) {
		key := artifactKey(name)
		if !seen[key] {
			seen[key] = true
			libraries = append(libraries, library)
		}
	}
	for _, library := range profile.Libraries {
		resolved, err := in.fabricLibrary(libsDir, library)
		if err != nil {
			return Runtime{}, err
		}
		add(library.Name, resolved)
	}
	for _, library := range game.Libraries {
		if !allowed(library.Rules, goos, arch) || !nativeMatches(library.Name, arch) {
			continue
		}
		artifact := library.Downloads.Artifact
		if artifact == nil {
			return Runtime{}, fmt.Errorf("no artifact download for %s", library.Name)
		}
		path, err := inside(libsDir, artifact.Path)
		if err != nil {
			return Runtime{}, err
		}
		resolved, err := downloadItem(path, artifact, library.Name)
		if err != nil {
			return Runtime{}, err
		}
		add(library.Name, resolved)
	}
	clientJar, err := downloadItem(filepath.Join(versionDir, p.Minecraft+".jar"), game.Downloads.Client, "client")
	if err != nil {
		return Runtime{}, err
	}
	wanted := map[string]item{clientJar.path: clientJar}
	for _, library := range libraries {
		wanted[library.path] = library
	}
	for _, object := range objects {
		wanted[object.path] = object
	}

	// Launcher files may be replaced between runs, even with same-sized bytes.
	if err := fetchAll(ctx, client, wanted); err != nil {
		return Runtime{}, err
	}

	classpath := make([]string, 0, len(libraries)+1)
	for _, library := range libraries {
		classpath = append(classpath, library.path)
	}
	classpath = append(classpath, clientJar.path)

	if mode != FullClient {
		return Runtime{Classpath: classpath, ClientJar: clientJar.path, MinecraftVersion: p.Minecraft}, nil
	}
	natives := filepath.Join(root, "natives")
	for _, directory := range []string{"java", "jna", "lwjgl", "netty"} {
		if err := os.MkdirAll(filepath.Join(natives, directory), 0o755); err != nil {
			return Runtime{}, err
		}
	}
	jvmArgs, err := vanillaJVMArgs(game.Arguments.JVM, natives, goos, arch)
	if err != nil {
		return Runtime{}, err
	}
	jvmArgs = append(jvmArgs, profile.Arguments.JVM...)
	return Runtime{
		JVMArgs:          jvmArgs,
		Classpath:        classpath,
		ClientJar:        clientJar.path,
		Assets:           gameAssets,
		AssetIndex:       assetIndex,
		MainClass:        knotMainClass,
		MinecraftVersion: p.Minecraft,
	}, nil
}

// versionMetadata fetches Mojang's version JSON by its pinned hash.
func (in Installer) versionMetadata(ctx context.Context, client *http.Client, versionDir string) (versionJSON, error) {
	p := in.Release
	url := "https://piston-meta.mojang.com/v1/packages/" + p.MinecraftSHA1 + "/" + p.Minecraft + ".json"
	metadata, err := newItem(filepath.Join(versionDir, p.Minecraft+".json"), url, p.MinecraftSHA1, -1)
	if err != nil {
		return versionJSON{}, err
	}
	// A published release can acquire revised metadata without changing its ID.
	if err := fetch(ctx, client, metadata); errors.Is(err, errConflict) {
		metadata.path = filepath.Join(in.Private, "metadata", p.MinecraftSHA1+".json")
		if err = fetch(ctx, client, metadata); err != nil {
			return versionJSON{}, err
		}
	} else if err != nil {
		return versionJSON{}, err
	}
	var game versionJSON
	if err := readJSON(metadata.path, &game); err != nil {
		return versionJSON{}, err
	}
	if game.ID != p.Minecraft || game.Java.Major != p.Java {
		return versionJSON{}, fmt.Errorf("metadata for %s (Java %d) disagrees with package.json", game.ID, game.Java.Major)
	}
	return game, nil
}

// fabricProfile fetches the Fabric Loader launch profile into the private directory.
func (in Installer) fabricProfile(ctx context.Context, client *http.Client) (profileJSON, error) {
	p := in.Release
	url := "https://meta.fabricmc.net/v2/versions/loader/" + p.Minecraft + "/" + p.FabricLoader + "/profile/json"
	path := filepath.Join(in.Private, "fabric", "profile-"+p.FabricLoader+"-"+p.Minecraft+".json")
	profileItem, err := newItem(path, url, "", -1)
	if err != nil {
		return profileJSON{}, err
	}
	if err := fetch(ctx, client, profileItem); err != nil {
		return profileJSON{}, err
	}
	var profile profileJSON
	if err := readJSON(profileItem.path, &profile); err != nil {
		return profileJSON{}, err
	}
	if profile.InheritsFrom != p.Minecraft {
		return profileJSON{}, fmt.Errorf("the Fabric profile targets Minecraft %s, expected %s", profile.InheritsFrom, p.Minecraft)
	}
	if profile.MainClass != knotMainClass {
		return profileJSON{}, fmt.Errorf("unexpected Fabric main class %q", profile.MainClass)
	}
	return profile, nil
}
