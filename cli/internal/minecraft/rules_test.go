package minecraft

import (
	"encoding/json"
	"reflect"
	"strings"
	"testing"
)

func rules(t *testing.T, text string) []rule {
	t.Helper()
	var result []rule
	if err := json.Unmarshal([]byte(strings.ReplaceAll(text, "'", `"`)), &result); err != nil {
		t.Fatal(err)
	}
	return result
}

func TestRulesSelectTheOperatingSystem(t *testing.T) {
	mac := rules(t, "[{'action':'allow','os':{'name':'osx'}}]")
	cases := []struct {
		rules []rule
		goos  string
		want  bool
	}{
		{nil, "osx", true},
		{[]rule{}, "osx", false},
		{mac, "osx", true},
		{mac, "linux", false},
		{rules(t, "[{'action':'allow','os':{'arch':'x86'}}]"), "osx", false},
		{rules(t, "[{'action':'allow'},{'action':'disallow','os':{'name':'osx'}}]"), "osx", false},
		{rules(t, "[{'action':'allow','features':{'is_demo_user':true}}]"), "osx", false},
	}
	for i, c := range cases {
		if got := allowed(c.rules, c.goos, "arm64"); got != c.want {
			t.Errorf("case %d: allowed = %v, want %v", i, got, c.want)
		}
	}
}

func TestNativesMatchTheProcessor(t *testing.T) {
	cases := []struct {
		name, arch string
		want       bool
	}{
		{"org.lwjgl:lwjgl:3:natives-macos-arm64", "arm64", true},
		{"org.lwjgl:lwjgl:3:natives-macos", "arm64", false},
		{"org.lwjgl:lwjgl:3:natives-macos", "x86_64", true},
		{"io.netty:kqueue:4:osx-aarch_64", "arm64", true},
		{"io.netty:kqueue:4:osx-x86_64", "arm64", false},
		{"org.lwjgl:lwjgl:3", "arm64", true},
	}
	for _, c := range cases {
		if got := nativeMatches(c.name, c.arch); got != c.want {
			t.Errorf("nativeMatches(%s, %s) = %v, want %v", c.name, c.arch, got, c.want)
		}
	}
}

func TestJVMArgumentsDropTheClasspathAndFillPlaceholders(t *testing.T) {
	var arguments []json.RawMessage
	text := `[{"rules":[{"action":"allow","os":{"name":"osx"}}],"value":["-XstartOnFirstThread"]},
		{"rules":[{"action":"allow","os":{"name":"windows"}}],"value":"-Xwindows"},
		"-Djava.library.path=${natives_directory}/java","-cp","${classpath}",
		"-Dbrand=${launcher_name}/${launcher_version}"]`
	if err := json.Unmarshal([]byte(text), &arguments); err != nil {
		t.Fatal(err)
	}
	got, err := vanillaJVMArgs(arguments, "/n", "osx", "arm64")
	if err != nil {
		t.Fatal(err)
	}
	want := []string{"-XstartOnFirstThread", "-Djava.library.path=/n/java", "-Dbrand=agent-minecraft/1"}
	if !reflect.DeepEqual(got, want) {
		t.Errorf("got %q, want %q", got, want)
	}
	if _, err := vanillaJVMArgs([]json.RawMessage{json.RawMessage(`"${new}"`)}, "/n", "osx", "arm64"); err == nil {
		t.Error("unknown placeholder accepted")
	}
}

func TestPlatformNamesAndArtifactKeys(t *testing.T) {
	if osName("darwin") != "osx" || osName("linux") != "linux" {
		t.Error("unexpected OS mapping")
	}
	if archName("arm64") != "arm64" || archName("386") != "x86" || archName("amd64") != "x86_64" {
		t.Error("unexpected architecture mapping")
	}
	if artifactKey("a:b:1") != "a:b" || artifactKey("a:b:1:natives-macos") != "a:b:natives-macos" {
		t.Error("unexpected artifact key")
	}
}
