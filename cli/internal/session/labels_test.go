package session

import (
	"image"
	"image/color"
	"path/filepath"
	"testing"

	"github.com/n1ckoates/agent-minecraft/cli/internal/preview/pictures"
)

func TestLabels(t *testing.T) {
	p := filepath.Join(t.TempDir(), "image.png")
	if err := pictures.WritePNG(p, image.NewRGBA(image.Rect(0, 0, 192, 120))); err != nil {
		t.Fatal(err)
	}
	row := object{"ref": "@b1", "x": 0.5, "y": 0.5}
	if err := annotate(p, []any{row, object{"ref": "@e2", "x": 0.0, "y": 1.0}}); err != nil {
		t.Fatal(err)
	}
	img, err := pictures.ReadImage(p)
	if err != nil {
		t.Fatal(err)
	}
	if row["px"] != 96 || row["py"] != 60 || img.NRGBAAt(96, 60) != (color.NRGBA{255, 227, 95, 255}) {
		t.Fatal(row)
	}
	a := labelRect(img.Bounds(), image.Pt(86, 60), image.Pt(35, 15), nil)
	b := labelRect(img.Bounds(), image.Pt(86, 60), image.Pt(35, 15), []image.Rectangle{a})
	if !a.In(img.Bounds()) || !b.In(img.Bounds()) || a.Overlaps(b) {
		t.Fatal(a, b)
	}
}

func TestInvalidTargetSyntax(t *testing.T) {
	for _, args := range [][]string{
		{"look-at", "entity", "42"}, {"use", "42"}, {"attack", "@e1", "@e2"},
		{"click", "@s1", "--shift", "--shift"}, {"click", "@w2", "--unknown"},
		{"fill", "@w1"}, {"hover", "@s1", "--right"}, {"screenshot", "x.png", "--labels"},
		{"wait", "crosshair"}, {"wait", "crosshair", "@b1", "--gone"},
	} {
		if _, err := parseStep(args); err == nil {
			t.Errorf("unexpectedly accepted %v", args)
		}
	}
}
