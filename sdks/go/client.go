package kompile

import (
	"bufio"
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"os"
	"strings"
	"time"
)

// Config configures a Kompile Harness SDK client.
type Config struct {
	BaseURL    string
	Token      string
	HTTPClient *http.Client
}

// Client is the top-level Mastra-style entrypoint for the Kompile Harness Runtime API (/v1/**).
type Client struct {
	baseURL string
	token   string
	http    *http.Client
}

// New creates a Kompile Harness client pointing at `kompile serve --port`.
func New(cfg Config) *Client {
	base := strings.TrimSpace(cfg.BaseURL)
	if base == "" {
		base = strings.TrimSpace(os.Getenv("KOMPILE_HARNESS_URL"))
	}
	if base == "" {
		base = "http://127.0.0.1:8787"
	}
	token := strings.TrimSpace(cfg.Token)
	if token == "" {
		token = strings.TrimSpace(os.Getenv("KOMPILE_MCP_TOKEN"))
	}
	hc := cfg.HTTPClient
	if hc == nil {
		hc = &http.Client{Timeout: 5 * time.Minute}
	}
	return &Client{
		baseURL: strings.TrimRight(base, "/"),
		token:   token,
		http:    hc,
	}
}

type HostTool struct {
	Name        string
	Description string
	InputSchema map[string]any
	Execute     func(ctx context.Context, args map[string]any) (any, error)
}

type HookDecision struct {
	Action          string         `json:"action"` // "allow" | "deny" | "rewrite"
	Reason          string         `json:"reason,omitempty"`
	RewrittenArgs   map[string]any `json:"rewrittenArgs,omitempty"`
	RewrittenOutput string         `json:"rewrittenOutput,omitempty"`
}

type HookHandler func(ctx context.Context, event map[string]any) (HookDecision, error)

type GuardrailPolicy struct {
	Mode         string   `json:"mode,omitempty"`
	DeniedTools  []string `json:"deniedTools,omitempty"`
	AllowedTools []string `json:"allowedTools,omitempty"`
	MaxSteps     int      `json:"maxSteps,omitempty"`
	MaxCostUsd   *float64 `json:"maxCostUsd,omitempty"`
	MaxTokens    *int64   `json:"maxTokens,omitempty"`
}

type AgentConfig struct {
	ID           string
	Name         string
	Description  string
	Instructions string
	Provider     string
	Model        string
	Thinking     string
	Tools        []string
	DeniedTools  []string
	HostTools    []HostTool
	PreToolHook  HookHandler
	PostToolHook HookHandler
	Guardrails   *GuardrailPolicy
	Memory       map[string]any
}

type GenerateOptions struct {
	SessionID    string           `json:"sessionId,omitempty"`
	ThreadID     string           `json:"threadId,omitempty"`
	ResourceID   string           `json:"resourceId,omitempty"`
	OutputSchema map[string]any   `json:"outputSchema,omitempty"`
	Guardrails   *GuardrailPolicy `json:"guardrails,omitempty"`
	Memory       map[string]any   `json:"memory,omitempty"`
	MaxSteps     int              `json:"maxSteps,omitempty"`
}

type AgentHandle struct {
	ID           string
	client       *Client
	hostTools    map[string]HostTool
	preToolHook  HookHandler
	postToolHook HookHandler
}

func (c *Client) Health(ctx context.Context) (map[string]any, error) {
	return c.DoJSON(ctx, http.MethodGet, "/v1/health", nil)
}

// RegisterAgent registers a code-first agent (mixing built-in Kompile tools + Go host tools/hooks).
func (c *Client) RegisterAgent(ctx context.Context, cfg AgentConfig) (*AgentHandle, error) {
	id := strings.TrimSpace(cfg.ID)
	if id == "" {
		id = strings.TrimSpace(cfg.Name)
	}
	if id == "" {
		return nil, fmt.Errorf("agent ID or Name is required")
	}

	hostMap := make(map[string]HostTool, len(cfg.HostTools))
	hostSpecs := make([]map[string]any, 0, len(cfg.HostTools))
	for _, ht := range cfg.HostTools {
		hostMap[ht.Name] = ht
		schema := ht.InputSchema
		if schema == nil {
			schema = map[string]any{"type": "object", "properties": map[string]any{}}
		}
		hostSpecs = append(hostSpecs, map[string]any{
			"name":        ht.Name,
			"description": ht.Description,
			"inputSchema": schema,
		})
	}

	tools := cfg.Tools
	if len(tools) == 0 {
		tools = []string{"*"}
	}
	body := map[string]any{
		"id":           id,
		"name":         cfg.Name,
		"description":  cfg.Description,
		"instructions": cfg.Instructions,
		"tools":        tools,
		"deniedTools":  cfg.DeniedTools,
		"hostTools":    hostSpecs,
	}
	if cfg.Provider != "" {
		body["provider"] = cfg.Provider
	}
	if cfg.Model != "" {
		body["model"] = cfg.Model
	}
	if cfg.Thinking != "" {
		body["thinking"] = cfg.Thinking
	}
	if cfg.PreToolHook != nil || cfg.PostToolHook != nil {
		body["hostHooks"] = map[string]any{
			"preToolUse":  cfg.PreToolHook != nil,
			"postToolUse": cfg.PostToolHook != nil,
		}
	}
	if cfg.Guardrails != nil {
		body["guardrails"] = cfg.Guardrails
	}
	if cfg.Memory != nil {
		body["memory"] = cfg.Memory
	}

	if _, err := c.DoJSON(ctx, http.MethodPost, "/v1/agents", body); err != nil {
		return nil, err
	}
	return &AgentHandle{
		ID:           id,
		client:       c,
		hostTools:    hostMap,
		preToolHook:  cfg.PreToolHook,
		postToolHook: cfg.PostToolHook,
	}, nil
}

func (a *AgentHandle) Generate(ctx context.Context, prompt string, opts *GenerateOptions) (map[string]any, error) {
	if len(a.hostTools) > 0 || a.preToolHook != nil || a.postToolHook != nil {
		var terminal map[string]any
		err := a.Stream(ctx, prompt, opts, func(eventType string, ev map[string]any) {
			if eventType == "result" || eventType == "error" || eventType == "cancelled" {
				terminal = ev
			}
		})
		if err != nil {
			return nil, err
		}
		if terminal == nil {
			return nil, fmt.Errorf("agent stream ended without terminal event")
		}
		return terminal, nil
	}
	body := buildRunBody(prompt, opts)
	return a.client.DoJSON(ctx, http.MethodPost, "/v1/agents/"+url.PathEscape(a.ID)+"/generate", body)
}

func (a *AgentHandle) Stream(
	ctx context.Context,
	prompt string,
	opts *GenerateOptions,
	onEvent func(eventType string, data map[string]any),
) error {
	body := buildRunBody(prompt, opts)
	return a.client.StreamSSE(ctx, "/v1/agents/"+url.PathEscape(a.ID)+"/stream", body, func(eventType string, data map[string]any) error {
		switch eventType {
		case "host_tool_call":
			if err := a.dispatchHostTool(ctx, data); err != nil {
				return err
			}
		case "hook_call":
			if err := a.dispatchHook(ctx, data); err != nil {
				return err
			}
		}
		if onEvent != nil {
			onEvent(eventType, data)
		}
		return nil
	})
}

func (a *AgentHandle) dispatchHostTool(ctx context.Context, data map[string]any) error {
	runID, _ := data["runId"].(string)
	callID, _ := data["callId"].(string)
	toolName, _ := data["tool"].(string)
	args, _ := data["args"].(map[string]any)

	ht, ok := a.hostTools[toolName]
	reply := map[string]any{"callId": callID}
	if !ok {
		reply["isError"] = true
		reply["error"] = fmt.Sprintf("No Go host handler registered for tool '%s'", toolName)
	} else {
		out, err := ht.Execute(ctx, args)
		if err != nil {
			reply["isError"] = true
			reply["error"] = err.Error()
		} else if s, isStr := out.(string); isStr {
			reply["output"] = s
		} else {
			reply["data"] = out
		}
	}
	_, err := a.client.DoJSON(ctx, http.MethodPost, "/v1/runs/"+url.PathEscape(runID)+"/tool-results", reply)
	return err
}

func (a *AgentHandle) dispatchHook(ctx context.Context, data map[string]any) error {
	runID, _ := data["runId"].(string)
	hookCallID, _ := data["hookCallId"].(string)
	evName, _ := data["event"].(string)

	handler := a.preToolHook
	if evName == "PostToolUse" {
		handler = a.postToolHook
	}
	decision := HookDecision{Action: "allow"}
	if handler != nil {
		d, err := handler(ctx, data)
		if err != nil {
			decision = HookDecision{Action: "deny", Reason: err.Error()}
		} else {
			decision = d
			if decision.Action == "" {
				decision.Action = "allow"
			}
		}
	}
	reply := map[string]any{
		"hookCallId": hookCallID,
		"action":     decision.Action,
	}
	if decision.Reason != "" {
		reply["reason"] = decision.Reason
	}
	if decision.RewrittenArgs != nil {
		reply["rewrittenArgs"] = decision.RewrittenArgs
	}
	if decision.RewrittenOutput != "" {
		reply["rewrittenOutput"] = decision.RewrittenOutput
	}
	_, err := a.client.DoJSON(ctx, http.MethodPost, "/v1/runs/"+url.PathEscape(runID)+"/hook-results", reply)
	return err
}

func buildRunBody(prompt string, opts *GenerateOptions) map[string]any {
	body := map[string]any{"prompt": prompt}
	if opts == nil {
		return body
	}
	if opts.SessionID != "" {
		body["sessionId"] = opts.SessionID
	}
	if opts.ThreadID != "" {
		body["threadId"] = opts.ThreadID
	}
	if opts.ResourceID != "" {
		body["resourceId"] = opts.ResourceID
	}
	if opts.OutputSchema != nil {
		body["outputSchema"] = opts.OutputSchema
	}
	if opts.Guardrails != nil {
		body["guardrails"] = opts.Guardrails
	}
	if opts.Memory != nil {
		body["memory"] = opts.Memory
	}
	if opts.MaxSteps > 0 {
		body["maxSteps"] = opts.MaxSteps
	}
	return body
}

// ── Direct Tools, Declarative Workflows, Memory, Graph, Guardrails, Evals ───

func (c *Client) ListTools(ctx context.Context) (map[string]any, error) {
	return c.DoJSON(ctx, http.MethodGet, "/v1/tools", nil)
}

func (c *Client) CallTool(ctx context.Context, name string, args map[string]any) (map[string]any, error) {
	return c.DoJSON(ctx, http.MethodPost, "/v1/tools/"+url.PathEscape(name)+"/call", map[string]any{"args": args})
}

func (c *Client) RegisterWorkflow(ctx context.Context, spec map[string]any) (map[string]any, error) {
	return c.DoJSON(ctx, http.MethodPost, "/v1/workflows", spec)
}

func (c *Client) RunWorkflow(ctx context.Context, workflowID string, input any) (map[string]any, error) {
	return c.DoJSON(ctx, http.MethodPost, "/v1/workflows/"+url.PathEscape(workflowID)+"/runs", map[string]any{"input": input})
}

func (c *Client) ResumeWorkflow(ctx context.Context, runID string, resumeData any) (map[string]any, error) {
	return c.DoJSON(ctx, http.MethodPost, "/v1/workflows/runs/"+url.PathEscape(runID)+"/resume", map[string]any{"resumeData": resumeData})
}

func (c *Client) MemoryRecall(ctx context.Context, query string, topK int) (map[string]any, error) {
	body := map[string]any{"query": query}
	if topK > 0 {
		body["topK"] = topK
	}
	return c.DoJSON(ctx, http.MethodPost, "/v1/memory/recall", body)
}

func (c *Client) MemorySave(ctx context.Context, name, content, memoryType string) (map[string]any, error) {
	return c.DoJSON(ctx, http.MethodPost, "/v1/memory/save", map[string]any{
		"name": name, "content": content, "memoryType": memoryType,
	})
}

func (c *Client) GraphVerify(ctx context.Context, atom string) (map[string]any, error) {
	return c.DoJSON(ctx, http.MethodPost, "/v1/graph/verify", map[string]any{"atom": atom})
}

func (c *Client) GraphQuery(ctx context.Context, conjuncts []map[string]any) (map[string]any, error) {
	return c.DoJSON(ctx, http.MethodPost, "/v1/graph/query", map[string]any{"conjuncts": conjuncts})
}

func (c *Client) GraphExplain(ctx context.Context, atom string) (map[string]any, error) {
	return c.DoJSON(ctx, http.MethodPost, "/v1/graph/explain", map[string]any{"atom": atom})
}

func (c *Client) RagSearch(ctx context.Context, query string, topK int) (map[string]any, error) {
	body := map[string]any{"query": query}
	if topK > 0 {
		body["topK"] = topK
	}
	return c.DoJSON(ctx, http.MethodPost, "/v1/rag/search", body)
}

func (c *Client) SetGuardrails(ctx context.Context, policy GuardrailPolicy) (map[string]any, error) {
	return c.DoJSON(ctx, http.MethodPut, "/v1/guardrails", policy)
}

func (c *Client) ScoreEval(ctx context.Context, req map[string]any) (map[string]any, error) {
	return c.DoJSON(ctx, http.MethodPost, "/v1/evals/score", req)
}

// ── Low-level JSON + SSE transport ──────────────────────────────────────────

func (c *Client) DoJSON(ctx context.Context, method, path string, body any) (map[string]any, error) {
	var reader io.Reader
	if body != nil {
		raw, err := json.Marshal(body)
		if err != nil {
			return nil, err
		}
		reader = bytes.NewReader(raw)
	}
	req, err := http.NewRequestWithContext(ctx, method, c.baseURL+path, reader)
	if err != nil {
		return nil, err
	}
	if body != nil {
		req.Header.Set("Content-Type", "application/json")
	}
	if c.token != "" {
		req.Header.Set("Authorization", "Bearer "+c.token)
	}
	resp, err := c.http.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()

	respBytes, err := io.ReadAll(resp.Body)
	if err != nil {
		return nil, err
	}
	out := map[string]any{}
	if len(bytes.TrimSpace(respBytes)) > 0 {
		if err := json.Unmarshal(respBytes, &out); err != nil {
			return nil, fmt.Errorf("invalid JSON response (%d): %w", resp.StatusCode, err)
		}
	}
	if resp.StatusCode >= 400 {
		return nil, fmt.Errorf("kompile harness error (%d): %v", resp.StatusCode, out["error"])
	}
	return out, nil
}

func (c *Client) StreamSSE(
	ctx context.Context,
	path string,
	body any,
	onEvent func(eventType string, data map[string]any) error,
) error {
	raw, err := json.Marshal(body)
	if err != nil {
		return err
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, c.baseURL+path, bytes.NewReader(raw))
	if err != nil {
		return err
	}
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("Accept", "text/event-stream")
	if c.token != "" {
		req.Header.Set("Authorization", "Bearer "+c.token)
	}
	resp, err := c.http.Do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	if resp.StatusCode >= 400 {
		errBytes, _ := io.ReadAll(resp.Body)
		return fmt.Errorf("kompile harness stream error (%d): %s", resp.StatusCode, string(errBytes))
	}

	scanner := bufio.NewScanner(resp.Body)
	scanner.Buffer(make([]byte, 0, 64*1024), 4*1024*1024)
	eventType := "message"
	var dataLines []string

	flush := func() error {
		if len(dataLines) == 0 {
			return nil
		}
		joined := strings.Join(dataLines, "\n")
		dataLines = dataLines[:0]
		evType := eventType
		eventType = "message"
		var parsed map[string]any
		if err := json.Unmarshal([]byte(joined), &parsed); err != nil {
			return err
		}
		if t, ok := parsed["type"].(string); ok && t != "" {
			evType = t
		}
		return onEvent(evType, parsed)
	}

	for scanner.Scan() {
		line := scanner.Text()
		if line == "" {
			if err := flush(); err != nil {
				return err
			}
		} else if strings.HasPrefix(line, ":") {
			continue
		} else if strings.HasPrefix(line, "event:") {
			eventType = strings.TrimSpace(line[6:])
		} else if strings.HasPrefix(line, "data:") {
			dataLines = append(dataLines, strings.TrimSpace(line[5:]))
		}
	}
	if err := scanner.Err(); err != nil {
		return err
	}
	return flush()
}
