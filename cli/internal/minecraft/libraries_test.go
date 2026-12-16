package minecraft

import "testing"

func TestMetadataCannotEscapeTheCacheOrUsePlainHTTP(t *testing.T) {
	if got, err := mavenPath("a.b:c:1:x"); err != nil || got != "a/b/c/1/c-1-x.jar" {
		t.Errorf("mavenPath = %q, %v", got, err)
	}
	if got, _ := mavenPath("a.b:c:1"); got != "a/b/c/1/c-1.jar" {
		t.Errorf("mavenPath without classifier = %q", got)
	}
	if _, err := mavenPath("a:b"); err == nil {
		t.Error("short Maven name accepted")
	}
	for _, relative := range []string{"../evil", "/evil", "a/../../evil", ".", ""} {
		if _, err := inside("/cache", relative); err == nil {
			t.Errorf("inside accepted %q", relative)
		}
	}
	if got, err := inside("/cache", "a/../b"); err != nil || got != "/cache/b" {
		t.Errorf("inside = %q, %v", got, err)
	}
	if _, err := newItem("/cache/a", "http://example.invalid/a", "", -1); err == nil {
		t.Error("plain HTTP accepted")
	}
	if _, err := newItem("/cache/a", "https://example.invalid/a", "ABC", -1); err == nil {
		t.Error("bad hash accepted")
	}
}
