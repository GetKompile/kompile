import { ToolUseEvent } from '@shared/models/api-models';

const MAX_LABEL_CHARS = 80;

/**
 * The label of a progress report a completed harness tool call posted, or null when the call is
 * anything else. Mirrors ProgressTool.isPost: an explicit action decides; without one, a call
 * that carries a summary posts. MCP-namespaced names (mcp__kompile__progress) count too.
 */
export function progressReportPosted(call: ToolUseEvent): string | null {
  const name = (call.toolName || call.tool || '')
    .replace(/^mcp__[^_]+__/, '')
    .replace(/^mcp_kompile_/, '')
    .replace(/^kompile_/, '');
  if (name !== 'progress' || call.status !== 'completed' || call.ok !== true) return null;
  let args: unknown = call.input;
  if (typeof args === 'string') {
    try { args = JSON.parse(args); } catch { return null; }
  }
  if (!args || typeof args !== 'object') return null;
  const params = args as Record<string, unknown>;
  const action = typeof params['action'] === 'string' ? params['action'].trim().toLowerCase() : '';
  const hasSummary = params['summary'] !== undefined && params['summary'] !== null;
  if (action ? action !== 'post' : !hasSummary) return null;
  const title = typeof params['title'] === 'string' ? params['title'].trim() : '';
  const summary = typeof params['summary'] === 'string' ? params['summary'].trim().split('\n')[0].trim() : '';
  const label = title || summary || 'report';
  return label.length > MAX_LABEL_CHARS ? label.slice(0, MAX_LABEL_CHARS - 1) + '…' : label;
}
