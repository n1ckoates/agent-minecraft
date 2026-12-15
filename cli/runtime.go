package main

import (
	"context"
	"crypto/sha1"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"regexp"
	"runtime"
	"strings"
	"sync"
	"syscall"
	"time"
)

// RuntimeFiles describes the vanilla client and Fabric Loader resolved into a local cache.
// Launch MainClass with JVMArgs and Classpath. The vanilla jar is on the classpath, which is
// where Knot looks for the game.
type RuntimeFiles struct {
	JVMArgs          []string
	Classpath        []string
	Assets           string
	AssetIndex       string
	MainClass        string
	MinecraftVersion string
}

const (
	knotMainClass = "net.fabricmc.loader.impl.launch.knot.KnotClient"
	objectsURL    = "https://resources.download.minecraft.net/"

	maxMetadata     = 8 << 20
	parallel        = 24
	attempts        = 4
	connectTimeout  = 15 * time.Second
	headerTimeout   = 30 * time.Second
	transferTimeout = 5 * time.Minute
)

// retryDelay doubles after each failed attempt. Tests shorten it.
var retryDelay = 500 * time.Millisecond

var installMu sync.Mutex

var sha1Pattern = regexp.MustCompile(`^[0-9a-f]{40}$`)

// item is a file to fetch. Size -1 means unknown; an empty hash means none is published.
type item struct {
	path string
	url  string
	sha1 string
	size int64
}

func newItem(path, url, sha1 string, size int64) (item, error) {
	if !strings.HasPrefix(url, "https://") {
		return item{}, fmt.Errorf("refusing non-HTTPS URL %s", url)
	}
	if sha1 != "" && !sha1Pattern.MatchString(sha1) {
		return item{}, fmt.Errorf("bad SHA-1 for %s", url)
	}
	return item{path: path, url: url, sha1: sha1, size: size}, nil
}

// Metadata shapes. Pointers and nil slices distinguish absent fields from empty ones.

type download struct {
	Path string `json:"path"`
	URL  string `json:"url"`
	SHA1 string `json:"sha1"`
	Size *int64 `json:"size"`
}

type ruleOS struct {
	Name *string `json:"name"`
	Arch *string `json:"arch"`
}

type rule struct {
	Action   string          `json:"action"`
	OS       *ruleOS         `json:"os"`
	Features json.RawMessage `json:"features"`
}

type versionJSON struct {
	ID   string `json:"id"`
	Java struct {
		Major int `json:"majorVersion"`
	} `json:"javaVersion"`
	AssetIndex struct {
		ID string `json:"id"`
		download
	} `json:"assetIndex"`
	Downloads struct {
		Client *download `json:"client"`
	} `json:"downloads"`
	Libraries []struct {
		Name      string `json:"name"`
		Rules     []rule `json:"rules"`
		Downloads struct {
			Artifact *download `json:"artifact"`
		} `json:"downloads"`
	} `json:"libraries"`
	Arguments struct {
		JVM []json.RawMessage `json:"jvm"`
	} `json:"arguments"`
}

type fabricLibraryJSON struct {
	Name string  `json:"name"`
	URL  string  `json:"url"`
	SHA1 *string `json:"sha1"`
	Size *int64  `json:"size"`
}

type profileJSON struct {
	InheritsFrom string              `json:"inheritsFrom"`
	MainClass    string              `json:"mainClass"`
	Libraries    []fabricLibraryJSON `json:"libraries"`
	Arguments    struct {
		JVM []string `json:"jvm"`
	} `json:"arguments"`
}

type assetIndexJSON struct {
	Objects map[string]struct {
		Hash string `json:"hash"`
		Size int64  `json:"size"`
	} `json:"objects"`
}

// installRuntime fetches and verifies the pinned client, libraries, loader and assets under
// root, an absolute .runtime directory. After one fully verified install, later calls trust
// file sizes and need no network for files already present.
func (p release) installRuntime(root string) (RuntimeFiles, error) {
	installMu.Lock()
	defer installMu.Unlock()
	if !filepath.IsAbs(root) {
		return RuntimeFiles{}, fmt.Errorf("runtime root must be absolute: %s", root)
	}
	root = filepath.Clean(root)
	if err := os.MkdirAll(root, 0o755); err != nil {
		return RuntimeFiles{}, err
	}
	lock, err := os.OpenFile(filepath.Join(root, ".lock"), os.O_CREATE|os.O_WRONLY, 0o644)
	if err != nil {
		return RuntimeFiles{}, err
	}
	defer lock.Close()
	if err := syscall.Flock(int(lock.Fd()), syscall.LOCK_EX); err != nil {
		return RuntimeFiles{}, fmt.Errorf("lock %s: %w", lock.Name(), err)
	}
	defer syscall.Flock(int(lock.Fd()), syscall.LOCK_UN)
	return p.install(context.Background(), newHTTPClient(), root, osName(runtime.GOOS), archName(runtime.GOARCH))
}

func newHTTPClient() *http.Client {
	transport := http.DefaultTransport.(*http.Transport).Clone()
	transport.DialContext = (&net.Dialer{Timeout: connectTimeout, KeepAlive: 30 * time.Second}).DialContext
	transport.TLSHandshakeTimeout = connectTimeout
	transport.ResponseHeaderTimeout = headerTimeout
	transport.MaxIdleConnsPerHost = parallel
	return &http.Client{Transport: transport, CheckRedirect: httpsRedirects}
}

func httpsRedirects(request *http.Request, via []*http.Request) error {
	if request.URL.Scheme != "https" {
		return fmt.Errorf("refusing redirect to %s", request.URL)
	}
	if len(via) >= 10 {
		return errors.New("too many redirects")
	}
	return nil
}

func (p release) install(ctx context.Context, client *http.Client, root, goos, arch string) (RuntimeFiles, error) {
	fabric := filepath.Join(root, "fabric")
	assets := filepath.Join(root, "assets")

	versionURL := "https://piston-meta.mojang.com/v1/packages/" + p.versionSHA1 + "/" + p.minecraftVersion + ".json"
	versionItem, err := newItem(filepath.Join(root, p.minecraftVersion+".json"), versionURL, p.versionSHA1, -1)
	if err != nil {
		return RuntimeFiles{}, err
	}
	if err := fetch(ctx, client, versionItem, false); err != nil {
		return RuntimeFiles{}, err
	}
	var version versionJSON
	if err := readJSON(versionItem.path, &version); err != nil {
		return RuntimeFiles{}, err
	}

	if version.ID != p.minecraftVersion || version.Java.Major != p.java {
		return RuntimeFiles{}, fmt.Errorf("metadata for %s (Java %d) disagrees with minecraft.properties", version.ID, version.Java.Major)
	}
	profileURL := "https://meta.fabricmc.net/v2/versions/loader/" + p.minecraftVersion + "/" + p.loaderVersion + "/profile/json"
	profileItem, err := newItem(
		filepath.Join(fabric, "profile-"+p.loaderVersion+"-"+p.minecraftVersion+".json"), profileURL, "", -1)
	if err != nil {
		return RuntimeFiles{}, err
	}
	if err := fetch(ctx, client, profileItem, false); err != nil {
		return RuntimeFiles{}, err
	}
	var profile profileJSON
	if err := readJSON(profileItem.path, &profile); err != nil {
		return RuntimeFiles{}, err
	}
	if profile.InheritsFrom != p.minecraftVersion {
		return RuntimeFiles{}, fmt.Errorf("Fabric profile targets Minecraft %s, expected %s", profile.InheritsFrom, p.minecraftVersion)
	}
	if profile.MainClass != knotMainClass {
		return RuntimeFiles{}, fmt.Errorf("unexpected Fabric main class %q", profile.MainClass)
	}

	assetIndex := version.AssetIndex.ID
	if assetIndex == "" {
		return RuntimeFiles{}, errors.New("version JSON has no asset index")
	}
	indexPath, err := inside(filepath.Join(assets, "indexes"), assetIndex+".json")
	if err != nil {
		return RuntimeFiles{}, err
	}
	indexItem, err := downloadItem(indexPath, &version.AssetIndex.download, "asset index")
	if err != nil {
		return RuntimeFiles{}, err
	}
	if err := fetch(ctx, client, indexItem, false); err != nil {
		return RuntimeFiles{}, err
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
		resolved, err := p.fabricLibrary(filepath.Join(fabric, "libraries"), library)
		if err != nil {
			return RuntimeFiles{}, err
		}
		add(library.Name, resolved)
	}
	for _, library := range version.Libraries {
		if !allowed(library.Rules, goos, arch) || !nativeMatches(library.Name, arch) {
			continue
		}
		artifact := library.Downloads.Artifact
		if artifact == nil {
			return RuntimeFiles{}, fmt.Errorf("no artifact download for %s", library.Name)
		}
		path, err := inside(filepath.Join(root, "libraries"), artifact.Path)
		if err != nil {
			return RuntimeFiles{}, err
		}
		resolved, err := downloadItem(path, artifact, library.Name)
		if err != nil {
			return RuntimeFiles{}, err
		}
		add(library.Name, resolved)
	}
	clientJar, err := downloadItem(filepath.Join(root, "client.jar"), version.Downloads.Client, "client")
	if err != nil {
		return RuntimeFiles{}, err
	}

	var index assetIndexJSON
	if err := readJSON(indexItem.path, &index); err != nil {
		return RuntimeFiles{}, err
	}
	objects, err := assetObjects(assets, index)
	if err != nil {
		return RuntimeFiles{}, err
	}
	wanted := map[string]item{clientJar.path: clientJar}
	for _, library := range libraries {
		wanted[library.path] = library
	}
	for _, object := range objects {
		wanted[object.path] = object
	}

	// After one fully verified install, sizes are enough to spot missing or truncated files.
	marker := filepath.Join(root, ".verified")
	stamp := p.stamp(goos, arch)
	existing, err := os.ReadFile(marker)
	verified := err == nil && string(existing) == stamp
	if err := fetchAll(ctx, client, wanted, verified); err != nil {
		return RuntimeFiles{}, err
	}
	if !verified {
		if err := os.WriteFile(marker, []byte(stamp), 0o644); err != nil {
			return RuntimeFiles{}, err
		}
	}

	classpath := make([]string, 0, len(libraries)+1)
	for _, library := range libraries {
		classpath = append(classpath, library.path)
	}
	classpath = append(classpath, clientJar.path)

	natives := filepath.Join(root, "natives")
	for _, directory := range []string{"java", "jna", "lwjgl", "netty"} {
		if err := os.MkdirAll(filepath.Join(natives, directory), 0o755); err != nil {
			return RuntimeFiles{}, err
		}
	}
	jvmArgs, err := vanillaJVMArgs(version.Arguments.JVM, natives, goos, arch)
	if err != nil {
		return RuntimeFiles{}, err
	}
	jvmArgs = append(jvmArgs, profile.Arguments.JVM...)
	return RuntimeFiles{
		JVMArgs:          jvmArgs,
		Classpath:        classpath,
		Assets:           assets,
		AssetIndex:       assetIndex,
		MainClass:        knotMainClass,
		MinecraftVersion: p.minecraftVersion,
	}, nil
}

// vanillaJVMArgs returns the official JVM arguments without the classpath, which callers
// build from Classpath.
func vanillaJVMArgs(arguments []json.RawMessage, natives, goos, arch string) ([]string, error) {
	var result []string
	for _, element := range arguments {
		value := element
		var conditional struct {
			Rules []rule          `json:"rules"`
			Value json.RawMessage `json:"value"`
		}
		if trimmed := strings.TrimSpace(string(element)); strings.HasPrefix(trimmed, "{") {
			if err := json.Unmarshal(element, &conditional); err != nil {
				return nil, fmt.Errorf("bad JVM argument %s: %w", element, err)
			}
			if !allowed(conditional.Rules, goos, arch) {
				continue
			}
			value = conditional.Value
		}
		var values []string
		if err := json.Unmarshal(value, &values); err != nil {
			var single string
			if err := json.Unmarshal(value, &single); err != nil {
				return nil, fmt.Errorf("bad JVM argument %s", value)
			}
			values = []string{single}
		}
		for _, argument := range values {
			if argument == "-cp" || argument == "${classpath}" {
				continue
			}
			argument = strings.ReplaceAll(argument, "${natives_directory}", natives)
			argument = strings.ReplaceAll(argument, "${launcher_name}", "agent-minecraft")
			argument = strings.ReplaceAll(argument, "${launcher_version}", "1")
			if strings.Contains(argument, "${") {
				return nil, fmt.Errorf("unknown JVM placeholder %s", argument)
			}
			result = append(result, argument)
		}
	}
	return result, nil
}

// allowed applies Mojang rules: denied unless the last matching rule allows. No rules means
// allowed.
func allowed(rules []rule, goos, arch string) bool {
	if rules == nil {
		return true
	}
	result := false
	for _, rule := range rules {
		// This launcher enables no optional features such as demo mode.
		if len(rule.Features) > 0 {
			continue
		}
		if rule.OS != nil {
			if rule.OS.Name != nil && *rule.OS.Name != goos {
				continue
			}
			if rule.OS.Arch != nil && *rule.OS.Arch != arch {
				continue
			}
		}
		result = rule.Action == "allow"
	}
	return result
}

// nativeMatches reads the CPU from the classifier, since rules only separate operating systems.
func nativeMatches(name, arch string) bool {
	parts := strings.Split(name, ":")
	if len(parts) < 4 {
		return true
	}
	classifier := parts[3]
	arm := strings.HasSuffix(classifier, "arm64") || strings.HasSuffix(classifier, "aarch_64")
	hasNatives := strings.HasPrefix(classifier, "natives-") || strings.HasSuffix(classifier, "x86_64") || arm
	return !hasNatives || arm == (arch == "arm64")
}

// osName maps GOOS to Mojang's operating system names.
func osName(goos string) string {
	switch goos {
	case "darwin":
		return "osx"
	case "windows":
		return "windows"
	default:
		return "linux"
	}
}

// archName maps GOARCH to Mojang's architecture names.
func archName(goarch string) string {
	switch goarch {
	case "arm64":
		return "arm64"
	case "386":
		return "x86"
	default:
		return "x86_64"
	}
}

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
	if relative == "" || filepath.IsAbs(relative) || strings.HasPrefix(relative, "/") {
		return "", fmt.Errorf("path escapes %s: %s", root, relative)
	}
	path := filepath.Join(root, relative)
	if path == root || !strings.HasPrefix(path, root+string(filepath.Separator)) {
		return "", fmt.Errorf("path escapes %s: %s", root, relative)
	}
	return path, nil
}

func (p release) fabricLibrary(root string, library fabricLibraryJSON) (item, error) {
	relative, err := mavenPath(library.Name)
	if err != nil {
		return item{}, err
	}
	path, err := inside(root, relative)
	if err != nil {
		return item{}, err
	}
	url := library.URL + relative
	if library.Name == "net.fabricmc:fabric-loader:"+p.loaderVersion {
		return newItem(path, url, p.loaderSHA1, p.loaderSize)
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

func assetObjects(assets string, index assetIndexJSON) ([]item, error) {
	if index.Objects == nil {
		return nil, errors.New("asset index has no objects")
	}
	seen := map[string]bool{}
	var objects []item
	for _, object := range index.Objects {
		if seen[object.Hash] {
			continue
		}
		seen[object.Hash] = true
		if !sha1Pattern.MatchString(object.Hash) {
			return nil, fmt.Errorf("bad asset hash %q", object.Hash)
		}
		relative := object.Hash[:2] + "/" + object.Hash
		path, err := inside(filepath.Join(assets, "objects"), relative)
		if err != nil {
			return nil, err
		}
		resolved, err := newItem(path, objectsURL+relative, object.Hash, object.Size)
		if err != nil {
			return nil, err
		}
		objects = append(objects, resolved)
	}
	return objects, nil
}

func readJSON(path string, target any) error {
	data, err := os.ReadFile(path)
	if err != nil {
		return err
	}
	if err := json.Unmarshal(data, target); err != nil {
		return fmt.Errorf("parse %s: %w", path, err)
	}
	return nil
}

func fetchAll(ctx context.Context, client *http.Client, items map[string]item, trustSize bool) error {
	ctx, cancel := context.WithCancel(ctx)
	defer cancel()
	queue := make(chan item)
	var once sync.Once
	var first error
	var workers sync.WaitGroup
	for range parallel {
		workers.Add(1)
		go func() {
			defer workers.Done()
			for next := range queue {
				if err := fetch(ctx, client, next, trustSize); err != nil {
					once.Do(func() {
						first = err
						cancel()
					})
				}
			}
		}()
	}
send:
	for _, next := range items {
		select {
		case queue <- next:
		case <-ctx.Done():
			break send
		}
	}
	close(queue)
	workers.Wait()
	if first != nil {
		return first
	}
	return ctx.Err()
}

func fetch(ctx context.Context, client *http.Client, item item, trustSize bool) error {
	if info, err := os.Stat(item.path); err == nil && info.Mode().IsRegular() {
		ok, err := matches(item.path, item, trustSize)
		if err != nil {
			return err
		}
		if ok {
			return nil
		}
	}
	if err := ctx.Err(); err != nil {
		return err
	}
	if err := os.MkdirAll(filepath.Dir(item.path), 0o755); err != nil {
		return err
	}
	// The install lock makes a fixed name safe, and reusing it leaves no litter after a crash.
	part := item.path + ".part"
	for attempt := 1; ; attempt++ {
		err := downloadTo(ctx, client, item, part)
		if err == nil {
			var ok bool
			ok, err = matches(part, item, false)
			if err == nil && !ok {
				err = fmt.Errorf("hash or size mismatch for %s", item.url)
			}
		}
		if err == nil {
			err = os.Rename(part, item.path)
			if err == nil {
				return nil
			}
		}
		os.Remove(part)
		if ctx.Err() != nil {
			return ctx.Err()
		}
		if attempt == attempts {
			return fmt.Errorf("could not download %s: %w", item.url, err)
		}
		select {
		case <-time.After(retryDelay << attempt):
		case <-ctx.Done():
			return ctx.Err()
		}
	}
}

func downloadTo(ctx context.Context, client *http.Client, item item, part string) error {
	limit := item.size
	if limit < 0 {
		limit = maxMetadata
	}
	// The header timeout stops at the headers, so the whole transfer has its own limit.
	ctx, cancel := context.WithTimeout(ctx, transferTimeout)
	defer cancel()
	request, err := http.NewRequestWithContext(ctx, http.MethodGet, item.url, nil)
	if err != nil {
		return err
	}
	request.Header.Set("User-Agent", "agent-minecraft")
	response, err := client.Do(request)
	if err != nil {
		return fmt.Errorf("transfer failed for %s: %w", item.url, err)
	}
	defer response.Body.Close()
	if response.StatusCode != http.StatusOK {
		return fmt.Errorf("HTTP %d for %s", response.StatusCode, item.url)
	}
	file, err := os.OpenFile(part, os.O_CREATE|os.O_WRONLY|os.O_TRUNC, 0o644)
	if err != nil {
		return err
	}
	written, err := io.Copy(file, io.LimitReader(response.Body, limit+1))
	if closeErr := file.Close(); err == nil {
		err = closeErr
	}
	if err != nil {
		return fmt.Errorf("transfer failed for %s: %w", item.url, err)
	}
	if written > limit {
		return fmt.Errorf("body exceeds %d bytes for %s", limit, item.url)
	}
	return nil
}

func matches(path string, item item, trustSize bool) (bool, error) {
	if item.size >= 0 {
		info, err := os.Stat(path)
		if err != nil {
			return false, err
		}
		if info.Size() != item.size {
			return false, nil
		}
		if trustSize {
			return true, nil
		}
	}
	if item.sha1 == "" {
		return parsesAsProfile(path), nil
	}
	file, err := os.Open(path)
	if err != nil {
		return false, err
	}
	defer file.Close()
	digest := sha1.New()
	if _, err := io.Copy(digest, file); err != nil {
		return false, err
	}
	return hex.EncodeToString(digest.Sum(nil)) == item.sha1, nil
}

func parsesAsProfile(path string) bool {
	var document map[string]json.RawMessage
	if err := readJSON(path, &document); err != nil {
		return false
	}
	_, ok := document["libraries"]
	return ok
}
