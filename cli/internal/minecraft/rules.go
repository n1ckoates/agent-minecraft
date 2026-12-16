package minecraft

import (
	"encoding/json"
	"fmt"
	"strings"
)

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

// osName maps the supported GOOS values to Mojang's operating system names.
func osName(goos string) string {
	if goos == "darwin" {
		return "osx"
	}
	return "linux"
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
