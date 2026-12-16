package minecraft

import (
	"encoding/json"
	"fmt"
	"os"
)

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

// parsesAsProfile stands in for a hash on the Fabric profile, which has none published.
func parsesAsProfile(path string) bool {
	var document map[string]json.RawMessage
	if err := readJSON(path, &document); err != nil {
		return false
	}
	_, ok := document["libraries"]
	return ok
}
