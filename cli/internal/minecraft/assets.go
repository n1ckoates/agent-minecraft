package minecraft

import (
	"context"
	"crypto/sha1"
	"encoding/hex"
	"errors"
	"fmt"
	"net/http"
	"os"
	"path/filepath"

	"github.com/n1ckoates/agent-minecraft/cli/internal/version"
)

const objectsURL = "https://resources.download.minecraft.net/"

// Mojang can revise an index without changing its ID. Minecraft expects both
// indexes/ and objects/ under one root. In that case give it a private index
// and a link to the shared objects. Downloads always target the real cache.
func resolveIndex(ctx context.Context, client *http.Client, index item, assets, local string) (string, string, error) {
	if err := fetch(ctx, client, index); !errors.Is(err, errConflict) {
		return assets, index.path, err
	}
	// Selecting a different launcher directory must never retarget a running client.
	key := sha1.Sum([]byte(assets + "\x00" + index.sha1))
	view := filepath.Join(local, "asset-views", hex.EncodeToString(key[:]))
	index.path = filepath.Join(view, "indexes", filepath.Base(index.path))
	if err := fetch(ctx, client, index); err != nil {
		return "", "", err
	}
	objects := filepath.Join(assets, "objects")
	link := filepath.Join(view, "objects")
	if err := os.Symlink(objects, link); err != nil {
		if !errors.Is(err, os.ErrExist) {
			return "", "", err
		}
		if target, err := os.Readlink(link); err != nil || target != objects {
			return "", "", fmt.Errorf("unexpected asset directory link: %s", link)
		}
	}
	return view, index.path, nil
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
		if !version.SHA1.MatchString(object.Hash) {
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
