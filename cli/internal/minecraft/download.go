package minecraft

import (
	"context"
	"crypto/sha1"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"

	"github.com/n1ckoates/agent-minecraft/cli/internal/version"
)

const (
	maxMetadata     = 8 << 20
	parallel        = 24
	attempts        = 4
	connectTimeout  = 15 * time.Second
	headerTimeout   = 30 * time.Second
	transferTimeout = 5 * time.Minute
)

// retryDelay doubles after each failed attempt. Tests shorten it.
var retryDelay = 500 * time.Millisecond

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
	if sha1 != "" && !version.SHA1.MatchString(sha1) {
		return item{}, fmt.Errorf("bad SHA-1 for %s", url)
	}
	return item{path: path, url: url, sha1: sha1, size: size}, nil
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

func fetchAll(ctx context.Context, client *http.Client, items map[string]item) error {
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
				if err := fetch(ctx, client, next); err != nil {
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

var errConflict = errors.New("existing file differs from the pinned Minecraft release")

func verify(target item) error {
	info, err := os.Stat(target.path)
	if err != nil {
		return err
	}
	if info.Mode().IsRegular() {
		ok, err := matches(target.path, target)
		if err != nil || ok {
			return err
		}
	}
	return fmt.Errorf("%w: %s (left untouched, set MINECRAFT_HOME to use a separate directory)", errConflict, target.path)
}

// All writers, including the launcher, may race. Linking a verified temporary
// file publishes its contents atomically without ever replacing the winner.
func publish(part string, target item) error {
	if err := os.Link(part, target.path); errors.Is(err, os.ErrExist) {
		return verify(target)
	} else {
		return err
	}
}

func fetch(ctx context.Context, client *http.Client, item item) error {
	if err := verify(item); !errors.Is(err, os.ErrNotExist) {
		return err
	}
	if err := ctx.Err(); err != nil {
		return err
	}
	dir := filepath.Dir(item.path)
	if err := os.MkdirAll(dir, 0755); err != nil {
		return err
	}
	tmp, err := os.CreateTemp(dir, ".agent-minecraft-*.part")
	if err != nil {
		return err
	}
	part := tmp.Name()
	defer os.Remove(part)
	if err := tmp.Close(); err != nil {
		return err
	}
	for attempt := 1; ; attempt++ {
		err := downloadTo(ctx, client, item, part)
		if err == nil {
			var ok bool
			ok, err = matches(part, item)
			if err == nil && !ok {
				err = fmt.Errorf("hash or size mismatch for %s", item.url)
			}
		}
		if err == nil {
			return publish(part, item)
		}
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

func matches(path string, item item) (bool, error) {
	if item.size >= 0 {
		info, err := os.Stat(path)
		if err != nil {
			return false, err
		}
		if info.Size() != item.size {
			return false, nil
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
