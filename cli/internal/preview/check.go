package preview

import (
	"encoding/json"
	"errors"
	"fmt"
	"path/filepath"
	"strings"

	"github.com/n1ckoates/agent-minecraft/cli/internal/preview/packcheck"
)

// Check references even when the codecs or GPU reject the pack, so one run
// reports both sets of problems. The registry belongs to this worker run.
func checkReferences(job EffectJob, raw json.RawMessage, workerErr error) (json.RawMessage, error) {
	events, err := packcheck.ReadKnownEvents(filepath.Join(job.Dir, packcheck.SoundEventsFile))
	if err != nil {
		return nil, errors.Join(workerErr, err)
	}
	report, err := packcheck.Check(job.ClientJar, job.Pack, events)
	if err != nil {
		return nil, errors.Join(workerErr, err)
	}
	if len(report.Failures) != 0 {
		return nil, errors.Join(workerErr, fmt.Errorf("FAILED %s", strings.Join(report.Failures, "\nFAILED ")))
	}
	if workerErr != nil {
		return nil, workerErr
	}
	var info map[string]any
	if err := json.Unmarshal(raw, &info); err != nil || info == nil {
		return nil, errors.New("invalid codec report")
	}
	for key, count := range report.Counts {
		if _, present := info[key]; !present {
			info[key] = count
		}
	}
	warnings, _ := info["warnings"].([]any)
	if warnings == nil {
		warnings = []any{}
	}
	for _, w := range report.Warnings {
		warnings = append(warnings, w)
	}
	info["warnings"] = warnings
	return json.Marshal(info)
}
