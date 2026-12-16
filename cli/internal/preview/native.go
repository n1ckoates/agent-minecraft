package preview

import (
	"bytes"
	"encoding/json"
	"errors"
	"fmt"
	"os/exec"
	"strings"
	"sync"

	"github.com/n1ckoates/agent-minecraft/cli/internal/preview/render"
	"github.com/n1ckoates/agent-minecraft/cli/internal/preview/saves"
)

func (e env) native(args []string, command string) error {
	// Defer Java and all library downloads until the first non-TSV read or effect.
	// A batch can use the same verified classpath for many workers.
	resolve := sync.OnceValues(func() (EffectJob, error) {
		java, err := e.lookJava()
		if err != nil {
			return EffectJob{}, fmt.Errorf("preview needs Java on PATH: %w", err)
		}
		client, cp, err := e.resolve(true)
		return EffectJob{Java: java, ClientJar: client, Classpath: cp}, err
	})
	worker := func(req, result any) error {
		job, err := resolve()
		if err != nil {
			return err
		}
		return readSave(job.Java, job.Classpath, req, result)
	}
	effect := func(folder, pack, backend, chain string, w, h int, ticks []int, start int) (map[string]any, error) {
		job, err := resolve()
		if err != nil {
			return nil, err
		}
		job.Dir, job.Pack, job.Backend, job.Chain = folder, pack, backend, chain
		job.Width, job.Height, job.Ticks, job.Start, job.Swap = w, h, ticks, start, -1
		ctx, stop := e.context()
		defer stop()
		info, err := RunEffects(ctx, job)
		if err != nil {
			return nil, err
		}
		return map[string]any{"effects": info.Effects}, nil
	}
	var defaults map[string]string
	var err error
	if command != "item" && command != "model" {
		defaults, err = blockDefaults(e.renderer)
		if err != nil {
			return err
		}
	}
	var out map[string]any
	if command == "inspect" {
		out, err = saves.Inspect(args, worker, defaults)
	} else {
		client, _, resolveErr := e.resolve(false)
		if resolveErr != nil {
			return resolveErr
		}
		if command == "slice" {
			out, err = saves.Slice(args, worker, client, defaults)
		} else {
			out, err = render.Run(args, client, defaults, worker, effect)
		}
	}
	// A batch may have a useful partial report even when some views failed.
	if out != nil {
		if writeErr := json.NewEncoder(e.stdout).Encode(out); writeErr != nil {
			return writeErr
		}
	}
	return err
}

func readSave(java, classpath string, request, result any) error {
	data, err := json.Marshal(request)
	if err != nil {
		return err
	}
	cmd := exec.Command(java, "-Djava.awt.headless=true", "-Dlog4j2.configurationFile=classpath:agent-minecraft-preview-logging.xml", "-cp", classpath, "com.nickoates.agentminecraft.preview.SaveWorker")
	cmd.Stdin = bytes.NewReader(data)
	var stderr bytes.Buffer
	cmd.Stderr = &stderr
	out, err := cmd.Output()
	if err != nil {
		lines := strings.Split(strings.TrimSpace(stderr.String()), "\n")
		var failure struct{ Error string }
		if json.Unmarshal([]byte(lines[len(lines)-1]), &failure) == nil && failure.Error != "" {
			return errors.New(failure.Error)
		}
		return fmt.Errorf("save worker: %w: %s", err, stderr.String())
	}
	if err := json.Unmarshal(out, result); err != nil {
		return fmt.Errorf("invalid save worker response: %w", err)
	}
	return nil
}
