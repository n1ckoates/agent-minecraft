package minecraft

import (
	"context"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"reflect"
	"strings"
	"sync/atomic"
	"testing"
)

func TestRevisedAssetIndexUsesPrivateView(t *testing.T) {
	var requests atomic.Int32
	server := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		requests.Add(1)
		io.WriteString(w, "abc")
	}))
	defer server.Close()
	local, assets := t.TempDir(), t.TempDir()
	index, err := newItem(filepath.Join(assets, "indexes", "36.json"), server.URL+"/36.json", abcSHA1, 3)
	if err != nil {
		t.Fatal(err)
	}
	if err := os.MkdirAll(filepath.Dir(index.path), 0755); err != nil {
		t.Fatal(err)
	}
	if err := os.MkdirAll(filepath.Join(assets, "objects"), 0755); err != nil {
		t.Fatal(err)
	}
	write(t, index.path, "new")
	write(t, filepath.Join(assets, "objects", "sample"), "sound")
	before := snapshotTree(t, assets)
	for range 2 {
		view, path, err := resolveIndex(context.Background(), server.Client(), index, assets, local)
		if err != nil {
			t.Fatal(err)
		}
		if !strings.HasPrefix(view, local+string(os.PathSeparator)) || path != filepath.Join(view, "indexes", "36.json") {
			t.Fatalf("wrong asset view %q", view)
		}
		if data, _ := os.ReadFile(path); string(data) != "abc" {
			t.Fatal("expected pinned index")
		}
		if data, _ := os.ReadFile(filepath.Join(view, "objects", "sample")); string(data) != "sound" {
			t.Fatal("missing shared object")
		}
	}
	if !reflect.DeepEqual(before, snapshotTree(t, assets)) {
		t.Fatal("changed launcher's asset tree")
	}
	if requests.Load() != 1 {
		t.Errorf("downloaded the private index %d times", requests.Load())
	}
}
