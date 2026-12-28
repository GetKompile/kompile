package kompile_test

import (
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"

	kompile "github.com/GetKompile/kompile/sdks/go"
)

func TestGoSdkEndToEnd(t *testing.T) {
	var mu sync.Mutex
	runs := map[string]map[string]any{}
	toolCh := make(chan map[string]any, 1)
	hookCh := make(chan map[string]any, 1)

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		var body map[string]any
		_ = json.NewDecoder(r.Body).Decode(&body)
		sendJSON := func(code int, v any) {
			w.Header().Set("Content-Type", "application/json")
			w.WriteHeader(code)
			_ = json.NewEncoder(w).Encode(v)
		}

		switch {
		case r.Method == http.MethodGet && r.URL.Path == "/v1/health":
			sendJSON(200, map[string]any{"status": "ok"})
		case r.Method == http.MethodPost && r.URL.Path == "/v1/agents":
			sendJSON(201, body)
		case r.Method == http.MethodPost && strings.HasSuffix(r.URL.Path, "/stream"):
			w.Header().Set("Content-Type", "text/event-stream")
			flusher := w.(http.Flusher)
			emit := func(ev string, d any) {
				b, _ := json.Marshal(d)
				fmt.Fprintf(w, "event: %s\ndata: %s\n\n", ev, string(b))
				flusher.Flush()
			}
			emit("session", map[string]any{"type": "session", "runId": "run-go-1"})
			emit("hook_call", map[string]any{"type": "hook_call", "runId": "run-go-1", "hookCallId": "h1", "event": "PreToolUse", "callId": "c1", "tool": "double", "args": map[string]any{"n": 5}})
			hk := <-hookCh
			args, _ := hk["rewrittenArgs"].(map[string]any)
			emit("host_tool_call", map[string]any{"type": "host_tool_call", "runId": "run-go-1", "callId": "c1", "tool": "double", "args": args})
			tr := <-toolCh
			emit("result", map[string]any{"type": "result", "runId": "run-go-1", "status": "completed", "text": fmt.Sprintf("Val=%v", tr["data"])})
		case r.Method == http.MethodPost && strings.HasSuffix(r.URL.Path, "/hook-results"):
			hookCh <- body
			sendJSON(202, map[string]any{"accepted": true})
		case r.Method == http.MethodPost && strings.HasSuffix(r.URL.Path, "/tool-results"):
			toolCh <- body
			sendJSON(202, map[string]any{"accepted": true})
		case r.Method == http.MethodPost && r.URL.Path == "/v1/workflows/runs/hybrid":
			mu.Lock()
			snap := map[string]any{"runId": "wf-go-1", "workflowId": body["workflowId"], "status": "running", "input": body["input"], "steps": map[string]any{}}
			runs["wf-go-1"] = snap
			mu.Unlock()
			sendJSON(201, snap)
		case r.Method == http.MethodPost && strings.HasPrefix(r.URL.Path, "/v1/workflows/runs/"):
			parts := strings.Split(r.URL.Path, "/")
			runID, action := parts[4], parts[5]
			mu.Lock()
			snap := runs[runID]
			steps := snap["steps"].(map[string]any)
			switch action {
			case "checkpoint":
				steps[body["stepId"].(string)] = map[string]any{"status": "completed", "output": body["output"]}
			case "suspend":
				snap["status"] = "suspended"
				snap["suspendPayload"] = body["payload"]
			case "resume":
				snap["status"] = "running"
				snap["resumeData"] = body["resumeData"]
			case "complete":
				snap["status"] = "completed"
				snap["output"] = body["output"]
			}
			mu.Unlock()
			sendJSON(200, snap)
		default:
			sendJSON(404, map[string]any{"error": r.URL.Path})
		}
	}))
	defer srv.Close()

	ctx := context.Background()
	client := kompile.New(kompile.Config{BaseURL: srv.URL})

	h, err := client.Health(ctx)
	if err != nil || h["status"] != "ok" {
		t.Fatalf("health failed: %v %v", h, err)
	}

	agent, err := client.RegisterAgent(ctx, kompile.AgentConfig{
		Name: "go-agent",
		HostTools: []kompile.HostTool{{
			Name: "double",
			Execute: func(_ context.Context, args map[string]any) (any, error) {
				n := int(args["n"].(float64))
				return n * 2, nil
			},
		}},
		PreToolHook: func(_ context.Context, _ map[string]any) (kompile.HookDecision, error) {
			return kompile.HookDecision{Action: "rewrite", RewrittenArgs: map[string]any{"n": 21}}, nil
		},
	})
	if err != nil {
		t.Fatalf("register agent: %v", err)
	}

	res, err := agent.Generate(ctx, "double it", nil)
	if err != nil || res["text"] != "Val=42" {
		t.Fatalf("unexpected generate result: %v %v", res, err)
	}

	wf := kompile.NewWorkflow("go-hybrid").
		Parallel("p", map[string]kompile.StepFn{
			"a": func(_ context.Context, _ *kompile.StepContext) (any, error) { return 10, nil },
			"b": func(_ context.Context, _ *kompile.StepContext) (any, error) { return 32, nil },
		}).
		Then("gate", func(_ context.Context, sc *kompile.StepContext) (any, error) {
			if sc.ResumeData == nil {
				return nil, sc.Suspend(map[string]any{"need": "ok"})
			}
			return map[string]any{"approved": true, "resume": sc.ResumeData}, nil
		})

	susp, err := wf.Run(ctx, client, map[string]any{"env": "prod"})
	if err != nil || susp["status"] != "suspended" {
		t.Fatalf("expected suspended: %v %v", susp, err)
	}
	done, err := wf.Resume(ctx, client, "wf-go-1", map[string]any{"by": "eve"})
	if err != nil || done["status"] != "completed" {
		t.Fatalf("expected completed: %v %v", done, err)
	}
}
