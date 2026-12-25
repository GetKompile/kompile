package kompile

import (
	"context"
	"errors"
	"fmt"
	"net/http"
	"net/url"
	"sync"
)

// SuspendError is returned by StepContext.Suspend to pause a hybrid workflow durably.
type SuspendError struct {
	StepID  string
	Payload any
}

func (e *SuspendError) Error() string {
	return fmt.Sprintf("workflow suspended at step %s", e.StepID)
}

type StepContext struct {
	RunID      string
	StepID     string
	Input      any
	Prev       any
	ResumeData any
	Steps      map[string]any
}

func (s *StepContext) Suspend(payload any) error {
	return &SuspendError{StepID: s.StepID, Payload: payload}
}

type StepFn func(ctx context.Context, sc *StepContext) (any, error)

type wfNode struct {
	kind     string // "seq" | "parallel" | "branch"
	id       string
	fn       StepFn
	branches map[string]StepFn
	when     func(ctx context.Context, sc *StepContext) bool
	elseFn   StepFn
}

// HybridWorkflow executes native Go step code locally while persisting checkpoints and
// suspend/resume snapshots inside the Kompile Harness.
type HybridWorkflow struct {
	ID    string
	nodes []wfNode
}

func NewWorkflow(id string) *HybridWorkflow {
	return &HybridWorkflow{ID: id}
}

func (w *HybridWorkflow) Then(stepID string, fn StepFn) *HybridWorkflow {
	w.nodes = append(w.nodes, wfNode{kind: "seq", id: stepID, fn: fn})
	return w
}

func (w *HybridWorkflow) Parallel(stepID string, branches map[string]StepFn) *HybridWorkflow {
	copied := make(map[string]StepFn, len(branches))
	for k, v := range branches {
		copied[k] = v
	}
	w.nodes = append(w.nodes, wfNode{kind: "parallel", id: stepID, branches: copied})
	return w
}

func (w *HybridWorkflow) Branch(stepID string, when func(context.Context, *StepContext) bool, thenFn, elseFn StepFn) *HybridWorkflow {
	w.nodes = append(w.nodes, wfNode{kind: "branch", id: stepID, when: when, fn: thenFn, elseFn: elseFn})
	return w
}

func (w *HybridWorkflow) Run(ctx context.Context, client *Client, input any) (map[string]any, error) {
	if input == nil {
		input = map[string]any{}
	}
	snap, err := client.DoJSON(ctx, http.MethodPost, "/v1/workflows/runs/hybrid", map[string]any{
		"workflowId": w.ID,
		"input":      input,
	})
	if err != nil {
		return nil, err
	}
	return w.drive(ctx, client, snap, nil)
}

func (w *HybridWorkflow) Resume(ctx context.Context, client *Client, runID string, resumeData any) (map[string]any, error) {
	snap, err := client.DoJSON(ctx, http.MethodPost, "/v1/workflows/runs/"+url.PathEscape(runID)+"/resume", map[string]any{
		"resumeData": resumeData,
	})
	if err != nil {
		return nil, err
	}
	return w.drive(ctx, client, snap, resumeData)
}

func (w *HybridWorkflow) drive(ctx context.Context, client *Client, snap map[string]any, activeResume any) (map[string]any, error) {
	runID, _ := snap["runId"].(string)
	input := snap["input"]
	completed := map[string]any{}
	prev := input

	if stepsMap, ok := snap["steps"].(map[string]any); ok {
		for sid, raw := range stepsMap {
			if st, ok := raw.(map[string]any); ok && st["status"] == "completed" {
				completed[sid] = st["output"]
				prev = st["output"]
			}
		}
	}

	makeCtx := func(stepID string) *StepContext {
		cp := make(map[string]any, len(completed))
		for k, v := range completed {
			cp[k] = v
		}
		return &StepContext{
			RunID: runID, StepID: stepID, Input: input, Prev: prev, ResumeData: activeResume, Steps: cp,
		}
	}

	for _, node := range w.nodes {
		if existing, done := completed[node.id]; done {
			prev = existing
			continue
		}
		var out any
		var stepErr error

		switch node.kind {
		case "seq":
			out, stepErr = node.fn(ctx, makeCtx(node.id))
		case "parallel":
			resMap := make(map[string]any, len(node.branches))
			var mu sync.Mutex
			var wg sync.WaitGroup
			for k, fn := range node.branches {
				k, fn := k, fn
				wg.Add(1)
				go func() {
					defer wg.Done()
					val, err := fn(ctx, makeCtx(k))
					mu.Lock()
					defer mu.Unlock()
					if err != nil && stepErr == nil {
						stepErr = err
					} else {
						resMap[k] = val
					}
				}()
			}
			wg.Wait()
			out = resMap
		case "branch":
			sc := makeCtx(node.id)
			if node.when(ctx, sc) {
				out, stepErr = node.fn(ctx, sc)
			} else if node.elseFn != nil {
				out, stepErr = node.elseFn(ctx, sc)
			} else {
				out = prev
			}
		}

		if stepErr != nil {
			var susp *SuspendError
			if errors.As(stepErr, &susp) {
				return client.DoJSON(ctx, http.MethodPost, "/v1/workflows/runs/"+url.PathEscape(runID)+"/suspend", map[string]any{
					"stepId":  susp.StepID,
					"payload": susp.Payload,
				})
			}
			return client.DoJSON(ctx, http.MethodPost, "/v1/workflows/runs/"+url.PathEscape(runID)+"/complete", map[string]any{
				"error": stepErr.Error(),
			})
		}

		if _, err := client.DoJSON(ctx, http.MethodPost, "/v1/workflows/runs/"+url.PathEscape(runID)+"/checkpoint", map[string]any{
			"stepId": node.id,
			"status": "completed",
			"output": out,
		}); err != nil {
			return nil, err
		}
		completed[node.id] = out
		prev = out
	}

	return client.DoJSON(ctx, http.MethodPost, "/v1/workflows/runs/"+url.PathEscape(runID)+"/complete", map[string]any{
		"output": prev,
	})
}
