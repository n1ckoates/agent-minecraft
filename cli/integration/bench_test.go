package integration

import (
	"path/filepath"
	"testing"
)

// BenchmarkCommand times whole CLI invocations, including process and JVM
// startup, against the fixture pack. Each command runs once untimed first so
// the renderer is already extracted. Compare runs on the same machine:
//
//	go test ./integration -run '^$' -bench . -benchtime 5x -count 3
func BenchmarkCommand(b *testing.B) {
	views := `[{"name": "top", "position": [0, 6, 0], "yaw": 0, "pitch": 90, "size": "160x100"},
  {"name": "front", "position": [0, 2, 4], "yaw": 180, "pitch": 10, "size": "160x100"}]`
	for _, bc := range []struct {
		name string
		args []string
	}{
		{"version", []string{"--version"}},
		{"texture", []string{"preview", "texture", "fixture:block/checker", "out.png", "--pack", "pack", "--scale", "64"}},
		{"block", []string{"preview", "block", "stone", "out.png", "--pack", "pack"}},
		{"item", []string{"preview", "item", "fixture:widget", "out.png", "--pack", "pack"}},
		{"model", []string{"preview", "model", "fixture:block/swatch", "out.png", "--pack", "pack"}},
		{"world", []string{"preview", "world", "world.tsv", "out.png", "0", "4", "4", "180", "40", "--pack", "pack"}},
		{"views", []string{"preview", "world", "world.tsv", "--views", "views.json", "--out", "out", "--pack", "pack", "--contact-sheet"}},
		{"inspect", []string{"preview", "inspect", "world.tsv", "0", "1", "0"}},
		{"slice", []string{"preview", "slice", "world.tsv", "--y", "0", "--out", "out.png", "--pack", "pack"}},
		{"error", []string{"preview", "texture", "fixture:block/missing", "out.png", "--pack", "pack"}},
	} {
		b.Run(bc.name, func(b *testing.B) {
			dir := workspace(b)
			if err := writeFile(filepath.Join(dir, "views.json"), []byte(views)); err != nil {
				b.Fatal(err)
			}
			want := 0
			if bc.name == "error" {
				want = 1
			}
			if r := cli(b, dir, bc.args...); r.code != want {
				b.Fatalf("expected exit %d\n%s", want, r)
			}
			b.ResetTimer()
			for range b.N {
				if r := cli(b, dir, bc.args...); r.code != want {
					b.Fatalf("expected exit %d\n%s", want, r)
				}
			}
		})
	}
}
