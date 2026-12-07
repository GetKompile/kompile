import { ToolUseEvent } from '@shared/models/api-models';
import { progressReportPosted } from './progress-report-notice';

describe('progressReportPosted', () => {
  const call = (input: unknown, extra: Partial<ToolUseEvent> = {}): ToolUseEvent => ({
    tool: 'progress', toolName: 'progress', callId: 'c1', status: 'completed', ok: true,
    input: typeof input === 'string' ? input : JSON.stringify(input), ...extra
  });

  it('labels a posted report by its title, else the first summary line', () => {
    expect(progressReportPosted(call({ action: 'post', title: 'Parser done', summary: 'All green' }))).toBe('Parser done');
    expect(progressReportPosted(call({ summary: 'First line\nsecond line' }))).toBe('First line');
    expect(progressReportPosted(call({ action: 'POST', summary: '' }))).toBe('report');
    expect(progressReportPosted(call({ summary: 'x'.repeat(200) }))!.length).toBe(80);
  });

  it('counts the MCP-namespaced tool name', () => {
    expect(progressReportPosted(call({ summary: 'via mcp' }, { toolName: 'mcp__kompile__progress' }))).toBe('via mcp');
    expect(progressReportPosted(call({ summary: 'via agy' }, { toolName: 'mcp_kompile_progress' }))).toBe('via agy');
    expect(progressReportPosted(call({ summary: 'via opencode' }, { toolName: 'kompile_progress' }))).toBe('via opencode');
  });

  it('ignores reads, failed or running calls, other tools and unparsable input', () => {
    expect(progressReportPosted(call({ action: 'read', n: 3 }))).toBeNull();
    expect(progressReportPosted(call({ n: 3 }))).toBeNull();
    expect(progressReportPosted(call({ action: 'read', summary: 'ignored' }))).toBeNull();
    expect(progressReportPosted(call({ summary: 's' }, { ok: false }))).toBeNull();
    expect(progressReportPosted(call({ summary: 's' }, { status: 'started' }))).toBeNull();
    expect(progressReportPosted(call({ summary: 's' }, { toolName: 'todowrite', tool: 'todowrite' }))).toBeNull();
    expect(progressReportPosted(call('{not json'))).toBeNull();
  });
});
