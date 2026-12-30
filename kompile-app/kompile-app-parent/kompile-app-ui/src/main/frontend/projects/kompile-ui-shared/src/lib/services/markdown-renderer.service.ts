/*
 *   Copyright 2025 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */

import { Injectable } from '@angular/core';
import { DomSanitizer, SafeHtml } from '@angular/platform-browser';
import { marked, Renderer, Tokens } from 'marked';
import hljs from 'highlight.js';
import DOMPurify, { Config as DOMPurifyConfig } from 'dompurify';
import { ToolCallChart, ToolCallRun, ToolCallSection, ToolUseEvent, ToolPresentation } from '../models/api-models';

/**
 * Represents a parsed segment of a message — either text content (which may contain markdown),
 * a thinking/reasoning block, or a tool use block.
 */
export interface MessageSegment {
  type: 'text' | 'thinking' | 'tool_use' | 'tool_call';
  content: string;
  /** For thinking blocks: whether the thinking is still in progress */
  isStreaming?: boolean;
  /** For tool_use blocks */
  toolName?: string;
  toolInput?: string;
  toolResult?: string;
  /** For tool_call segments: a kompile harness tool call, drawn as the CLI draws it. */
  toolCall?: ToolCallView;
  /**
   * Pre-rendered, sanitized HTML for text/thinking segments. Populated once by
   * the chat component so the expensive marked + highlight.js render does not
   * run on every Angular change-detection pass.
   */
  renderedContent?: SafeHtml;
}

/**
 * A kompile harness tool call as the CLI REPL prints it: the row (name, action, outcome, title,
 * metadata, preview) and the bounded detail sections under it, highlighted once.
 */
export interface ToolCallView {
  name: string;
  /** running: started while the answer streams; stopped: started, never completed. */
  state: 'running' | 'ok' | 'failed' | 'stopped';
  action?: string;
  error?: string;
  title?: string;
  metadata?: string;
  duration?: string;
  preview?: string;
  sections: ToolCallSectionView[];
  /** The tool's chart of the same answer, drawn by ToolCallChartComponent. */
  chart?: ToolCallChart;
  /** Inline screenshots rendered inside the tool card with optional click crosshair overlay. */
  images?: ToolCallScreenshotView[];
  /** Present only after host identity, success and registration checks. Never HTML. */
  presentation?: ToolPresentation;
}

export interface ToolCallScreenshotView {
  dataUrl: string;
  mimeType: string;
  path?: string;
  width?: number;
  height?: number;
  caption: string;
  crosshair?: { xPct: number; yPct: number; label: string };
}

/** A host-owned registration, never populated from a model or descriptor. */
export interface ToolPresentationRegistration {
  readonly kind: string;
  readonly serverId: string;
  readonly toolName: string;
  readonly validateData: (data: Readonly<Record<string, unknown>>) => boolean;
}
export interface ToolPresentationContext {
  readonly sessionId: string;
  readonly registrations: readonly ToolPresentationRegistration[];
}

/** Shared live/history boundary. Products alone register kinds and their data schemas. */
export function validateToolPresentation(call: ToolUseEvent, context?: ToolPresentationContext): ToolPresentation | undefined {
  if (!context || call.status !== 'completed' || call.ok !== true || call.detail?.error) return undefined;
  const value = call.detail?.presentation;
  const record = (item: unknown): item is Record<string, unknown> => !!item && typeof item === 'object' && !Array.isArray(item);
  const exact = (item: unknown, keys: string[]) => record(item) && Object.keys(item).length === keys.length
    && keys.every(key => Object.prototype.hasOwnProperty.call(item, key));
  const id = (item: unknown): item is string => typeof item === 'string' && /^[A-Za-z0-9][A-Za-z0-9_.:-]{0,255}$/.test(item);
  if (!exact(value, ['version', 'kind', 'data', 'source', 'identity']) || !value || value.version !== 1
    || typeof value.kind !== 'string' || value.kind.length > 128 || !record(value.data)
    || !exact(value.source, ['serverId', 'toolName']) || !id(value.source.serverId) || !id(value.source.toolName)
    || !exact(value.identity, ['sessionId', 'turnId', 'callId']) || !id(value.identity.sessionId)
    || !id(value.identity.callId) || typeof value.identity.turnId !== 'string' || !/^[0-9a-f]{32}$/.test(value.identity.turnId)
    || value.identity.sessionId !== context.sessionId || value.identity.callId !== call.callId) return undefined;
  // Gateway-mediated calls (mcp_tool_call) carry the inner tool identity in the envelope's
  // source block, which the CLI sets from the actual dispatched tool — not caller-controlled.
  // Direct calls carry the full namespace id. Both paths are trusted because the source block
  // is CLI-generated provenance, not model-supplied.
  const GATEWAY_TOOLS = new Set(['mcp_tool_call']);
  const matches = (name: string) => name === value.source.toolName
    || name === `mcp__${value.source.serverId}__${value.source.toolName}`
    || name === `mcp_${value.source.serverId}_${value.source.toolName}`
    || name === `${value.source.serverId}_${value.source.toolName}`;
  if (!GATEWAY_TOOLS.has(call.tool) && !matches(call.toolName || call.tool)) return undefined;
  if (call.tool && !GATEWAY_TOOLS.has(call.tool) && !matches(call.tool)) return undefined;
  const registration = context.registrations.find(item => item.kind === value.kind
    && item.serverId === value.source.serverId && item.toolName === value.source.toolName);
  if (!registration) return undefined;
  try {
    // Snapshot JSON only. The registration may reject unknown fields; no caller-owned object is retained.
    const json = JSON.stringify(value);
    if (json.length > 16384) return undefined;
    const copy: ToolPresentation = JSON.parse(json);
    if (!registration.validateData(copy.data)) return undefined;
    const freeze = (item: any): any => {
      if (item && typeof item === 'object') { Object.values(item).forEach(freeze); Object.freeze(item); }
      return item;
    };
    return freeze(copy);
  } catch { return undefined; }
}

/** One detail section: sanitized highlighted runs, or diff lines colored by prefix. */
export interface ToolCallSectionView {
  label: string;
  diff: boolean;
  html: SafeHtml;
  note?: string;
}

/**
 * Service that handles markdown rendering with syntax highlighting,
 * thinking block extraction, and tool use formatting.
 */
/**
 * DOMPurify configuration that allows the full set of HTML that marked +
 * highlight.js produces, plus the data-code attribute on the copy button that
 * the renderer injects itself.  Everything else is stripped.
 *
 * Explicit choices:
 *  - ALLOWED_URI_REGEXP: only http(s) and mailto — blocks javascript: / data:
 *  - ADD_ATTR: data-code (copy button payload), data-message-id, data-source-index
 *    (source-ref spans injected by getContentWithSourceLinks), target (links)
 *  - FORCE_BODY: sanitize as a full fragment, not as innerHTML of a specific element
 *  - RETURN_DOM_FRAGMENT: false (we want a string back)
 *  - NO onclick or other inline event handlers — copy button uses a delegated
 *    @HostListener in the rendering components instead of an inline handler,
 *    so that LLM-supplied onclick attributes are always stripped here.
 *
 * After sanitization, links that survived still get rel="noopener noreferrer"
 * via the marked link renderer, which runs before sanitization.
 */
const DOMPURIFY_CONFIG: DOMPurifyConfig = {
  ALLOWED_TAGS: [
    // Block
    'div', 'p', 'pre', 'blockquote', 'details', 'summary',
    // Headings
    'h1', 'h2', 'h3', 'h4', 'h5', 'h6',
    // Inline
    'span', 'strong', 'b', 'em', 'i', 'u', 's', 'del', 'ins', 'mark', 'small', 'sup', 'sub',
    // Lists
    'ul', 'ol', 'li',
    // Code
    'code',
    // Tables
    'table', 'thead', 'tbody', 'tfoot', 'tr', 'th', 'td',
    // Media
    'img', 'a',
    // Line
    'hr', 'br',
    // Interactive (copy button)
    'button',
  ],
  ALLOWED_ATTR: [
    'class', 'id', 'href', 'src', 'alt', 'title',
    'target', 'rel',
    'colspan', 'rowspan',
    'open',          // <details open>
    'data-code',                          // copy button payload (URL-encoded source)
    'data-message-id', 'data-source-index', // source-ref spans
    // NOTE: 'onclick' is intentionally absent — inline event handlers are
    // stripped from ALL content (including LLM responses). Copy behaviour is
    // implemented via delegated @HostListener in the rendering components.
  ],
  ALLOWED_URI_REGEXP: /^(?:https?|mailto):/i,
  FORCE_BODY: true,
};

@Injectable({ providedIn: 'root' })
export class MarkdownRendererService {

  private markedInstance: typeof marked;

  /**
   * Languages considered during auto-detection for fenced code blocks that omit
   * a language hint. highlightAuto() with no subset scans every registered
   * grammar (~190), which dominates render time for transcripts full of
   * unlabeled code blocks; restricting it to the languages that actually appear
   * in chat keeps detection fast while preserving useful highlighting.
   */
  private static readonly AUTO_DETECT_LANGUAGES = [
    'typescript', 'javascript', 'python', 'java', 'json', 'bash', 'shell',
    'xml', 'html', 'yaml', 'sql', 'css', 'markdown', 'c', 'cpp', 'csharp',
    'go', 'rust', 'kotlin', 'dockerfile', 'ini', 'diff', 'plaintext'
  ];

  /**
   * highlight.js languages for the CLI highlighter's families, for a tool-detail run whose file
   * names no language highlight.js knows.
   */
  private static readonly FAMILY_LANGUAGES = new Map<string, string>([
    ['clike', 'java'], ['hash', 'bash'], ['python', 'python'], ['sql', 'sql'], ['markup', 'xml']
  ]);

  private static readonly MAX_HIGHLIGHT_CHARS = 32_768;
  private static readonly MAX_AUTO_HIGHLIGHT_CHARS = 12_000;

  /** File names and extensions the CLI styles that highlight.js knows by another name. */
  private static readonly FILE_LANGUAGES = new Map<string, string>([
    ['cu', 'cpp'], ['cuh', 'cpp'], ['jsonl', 'json'], ['ndjson', 'json'], ['cmakelists.txt', 'cmake']
  ]);

  constructor(private sanitizer: DomSanitizer) {
    this.markedInstance = marked;
    this.configureMarked();
  }

  /**
   * Sanitize raw HTML with DOMPurify and wrap the result as Angular SafeHtml.
   * This is the ONE choke-point that all innerHTML bindings must flow through;
   * bypassing Angular's sanitizer is safe here because DOMPurify has already
   * stripped every dangerous construct.
   */
  sanitizeAndTrust(html: string): SafeHtml {
    const clean = DOMPurify.sanitize(html, DOMPURIFY_CONFIG) as unknown as string;
    return this.sanitizer.bypassSecurityTrustHtml(clean);
  }

  private configureMarked(): void {
    const renderer = new Renderer();

    // Custom code block renderer with language label and copy button
    renderer.code = ({ text, lang }: Tokens.Code): string => {
      const language = lang && hljs.getLanguage(lang) ? lang : '';
      const displayLang = language || 'text';
      let highlighted: string;

      if (language) {
        if (text.length > MarkdownRendererService.MAX_HIGHLIGHT_CHARS) {
          highlighted = this.escapeHtml(text);
        } else {
          try {
            highlighted = hljs.highlight(text, { language }).value;
          } catch {
            highlighted = this.escapeHtml(text);
          }
        }
      } else {
        if (text.length > MarkdownRendererService.MAX_AUTO_HIGHLIGHT_CHARS) {
          highlighted = this.escapeHtml(text);
        } else {
          try {
            highlighted = hljs.highlightAuto(text, MarkdownRendererService.AUTO_DETECT_LANGUAGES).value;
          } catch {
            highlighted = this.escapeHtml(text);
          }
        }
      }

      return `<div class="code-block-wrapper">
        <div class="code-block-header">
          <span class="code-lang-label">${this.escapeHtml(displayLang)}</span>
          <button class="code-copy-btn" data-code="${encodeURIComponent(text)}">Copy</button>
        </div>
        <pre class="code-block"><code class="hljs language-${this.escapeHtml(displayLang)}">${highlighted}</code></pre>
      </div>`;
    };

    // Inline code
    renderer.codespan = ({ text }: Tokens.Codespan): string => {
      return `<code class="inline-code">${this.escapeHtml(text)}</code>`;
    };

    // Tables
    renderer.table = ({ header, rows }: Tokens.Table): string => {
      const headerCells = header.map((cell: any) =>
        `<th>${this.markedInstance.parseInline(cell.text)}</th>`
      ).join('');

      const bodyRows = rows.map((row: any) => {
        const cells = row.map((cell: any) =>
          `<td>${this.markedInstance.parseInline(cell.text)}</td>`
        ).join('');
        return `<tr>${cells}</tr>`;
      }).join('');

      return `<div class="table-wrapper"><table class="md-table">
        <thead><tr>${headerCells}</tr></thead>
        <tbody>${bodyRows}</tbody>
      </table></div>`;
    };

    // Blockquote
    renderer.blockquote = ({ text }: Tokens.Blockquote): string => {
      return `<blockquote class="md-blockquote">${text}</blockquote>`;
    };

    // Links open in new tab
    renderer.link = ({ href, title, text }: Tokens.Link): string => {
      const titleAttr = title ? ` title="${this.escapeHtml(title)}"` : '';
      return `<a href="${this.escapeHtml(href)}" target="_blank" rel="noopener noreferrer" class="md-link"${titleAttr}>${text}</a>`;
    };

    this.markedInstance.setOptions({
      renderer,
      breaks: true,
      gfm: true,
    });
  }

  /**
   * Parse a raw message string into segments: text, thinking blocks, tool_use blocks.
   * Handles:
   *   <thinking>...</thinking> — thinking/reasoning blocks
   *   [tool:Name]...input...[/tool] — tool call blocks (from CLI transcript parsing)
   *   [tool-result]...output...[/tool-result] — tool result blocks
   */
  parseMessageSegments(content: string, isStreaming: boolean = false): MessageSegment[] {
    if (!content) return [];

    // Combined pattern matching all structured block types in order of appearance.
    // Each block is extracted and the text between/around them becomes text segments.
    const blockPattern = /(<thinking>[\s\S]*?<\/thinking>)|(\[tool:([^\]]+)\]\n?([\s\S]*?)\n?\[\/tool\])|(\[tool-result\]\n?([\s\S]*?)\n?\[\/tool-result\])/g;
    // Pattern for unclosed thinking block (streaming)
    const unclosedThinkingPattern = /<thinking>([\s\S]*)$/;

    const segments: MessageSegment[] = [];
    let lastIndex = 0;
    let match: RegExpExecArray | null;

    blockPattern.lastIndex = 0;

    while ((match = blockPattern.exec(content)) !== null) {
      // Add text before this block
      if (match.index > lastIndex) {
        const textBefore = content.substring(lastIndex, match.index).trim();
        if (textBefore) {
          segments.push({ type: 'text', content: textBefore });
        }
      }

      if (match[1]) {
        // <thinking>...</thinking>
        const inner = match[1].replace(/<\/?thinking>/g, '').trim();
        segments.push({ type: 'thinking', content: inner, isStreaming: false });
      } else if (match[2]) {
        // [tool:Name]...input...[/tool]
        const toolName = MarkdownRendererService.prettifyToolName(match[3]);
        const toolInput = (match[4] || '').trim();
        segments.push({
          type: 'tool_use',
          content: '',
          toolName,
          toolInput: toolInput || undefined
        });
      } else if (match[5]) {
        // [tool-result]...output...[/tool-result]
        const toolResult = (match[6] || '').trim();
        segments.push({
          type: 'tool_use',
          content: '',
          toolName: 'Result',
          toolResult: toolResult || undefined
        });
      }

      lastIndex = match.index + match[0].length;
    }

    // Check for remaining content after last match
    const afterMatches = content.substring(lastIndex);

    if (afterMatches) {
      // Check for unclosed thinking block (during streaming)
      const unclosed = unclosedThinkingPattern.exec(afterMatches);
      if (unclosed && isStreaming) {
        const textBefore = afterMatches.substring(0, unclosed.index).trim();
        if (textBefore) {
          segments.push({ type: 'text', content: textBefore });
        }
        segments.push({
          type: 'thinking',
          content: unclosed[1].trim(),
          isStreaming: true
        });
      } else {
        const text = afterMatches.trim();
        if (text) {
          segments.push({ type: 'text', content: text });
        }
      }
    }

    // If no segments were created, treat entire content as text
    if (segments.length === 0 && content.trim()) {
      segments.push({ type: 'text', content: content });
    }

    return segments;
  }

  /**
   * The CLI's row and detail for one harness tool call. A started call is running while the
   * answer streams and stopped once it ends without a result; a completed call carries the row
   * the CLI printed and its bounded sections, highlighted here.
   */
  renderToolCall(call: ToolUseEvent, streaming: boolean, context?: ToolPresentationContext): ToolCallView {
    const completed = call.status === 'completed';
    // Native subprocesses also publish bounded detail snapshots while a tool is running.
    const detail = call.detail;
    const rawTool = call.toolName || call.tool || '';
    const action = detail?.action || MarkdownRendererService.prettifyToolInput(rawTool, call.input);
    return {
      name: MarkdownRendererService.prettifyToolName(detail?.displayName || rawTool),
      state: completed ? (call.ok === false ? 'failed' : 'ok') : (streaming ? 'running' : 'stopped'),
      action,
      error: detail?.error,
      title: detail?.title,
      metadata: detail?.metadata,
      duration: completed ? MarkdownRendererService.formatToolDuration(call.durationMs) : undefined,
      preview: detail?.preview,
      sections: (detail?.sections || []).map(section => ({
        label: section.label,
        diff: section.diff === true,
        html: this.sanitizeAndTrust(section.diff === true ? this.diffHtml(section) : this.highlightRuns(section)),
        note: section.note
      })),
      chart: completed ? detail?.chart : undefined,
      images: completed ? MarkdownRendererService.buildToolScreenshots(call) : undefined,
      presentation: validateToolPresentation(call, context)
    };
  }

  /** Extract safe data:image/ screenshots and optional click crosshair from tool call input. */
  static buildToolScreenshots(call: ToolUseEvent): ToolCallScreenshotView[] | undefined {
    const raw = call.detail?.images;
    if (!Array.isArray(raw) || raw.length === 0) return undefined;
    const click = MarkdownRendererService.parseToolClickCoords(call.input);
    const out: ToolCallScreenshotView[] = [];
    for (const img of raw) {
      if (!img || typeof img.dataUrl !== 'string' || !img.dataUrl.startsWith('data:image/')) continue;
      let crosshair: { xPct: number; yPct: number; label: string } | undefined;
      if (click) {
        let xPct: number | undefined;
        let yPct: number | undefined;
        if (click.normalized1000) {
          xPct = Math.max(0, Math.min(100, click.x / 10));
          yPct = Math.max(0, Math.min(100, click.y / 10));
        } else if (img.width && img.height && img.width > 0 && img.height > 0) {
          xPct = Math.max(0, Math.min(100, (click.x / img.width) * 100));
          yPct = Math.max(0, Math.min(100, (click.y / img.height) * 100));
        }
        if (xPct !== undefined && yPct !== undefined) {
          crosshair = { xPct, yPct, label: `(${Math.round(click.x)}, ${Math.round(click.y)})` };
        }
      }
      const dims = img.width && img.height ? `${img.width}×${img.height}` : '';
      const name = img.path ? img.path.split(/[\\/]/).pop() || img.path : 'screenshot';
      const caption = [name, dims, crosshair?.label].filter(Boolean).join(' · ');
      out.push({
        dataUrl: img.dataUrl,
        mimeType: img.mimeType || 'image/png',
        path: img.path,
        width: img.width,
        height: img.height,
        caption,
        crosshair
      });
    }
    return out.length > 0 ? out : undefined;
  }

  private static parseToolClickCoords(input: string | undefined): { x: number; y: number; normalized1000: boolean } | undefined {
    if (!input || !input.trim().startsWith('{')) return undefined;
    try {
      const obj = JSON.parse(input) as Record<string, unknown>;
      if (typeof obj['x'] === 'number' && typeof obj['y'] === 'number'
          && Number.isFinite(obj['x']) && Number.isFinite(obj['y'])) {
        const rawMode = typeof obj['coord_mode'] === 'string'
          ? obj['coord_mode']
          : (typeof obj['coordMode'] === 'string' ? obj['coordMode'] : '');
        const mode = rawMode.toLowerCase();
        return { x: obj['x'], y: obj['y'], normalized1000: mode.includes('1000') || mode === 'normalized' };
      }
    } catch {
      // ignore non-JSON inputs
    }
    return undefined;
  }

  /** Compact duration label matching TerminalRenderer.formatToolDuration; undefined when unmeasured. */
  static formatToolDuration(ms: number | undefined): string | undefined {
    if (ms == null || !Number.isFinite(ms) || ms <= 0) return undefined;
    if (ms < 1000) return `${Math.round(ms)}ms`;
    if (ms < 60_000) return `${(ms / 1000).toFixed(1)}s`;
    const minutes = Math.floor(ms / 60_000);
    const seconds = Math.floor((ms % 60_000) / 1000);
    return seconds > 0 ? `${minutes}m ${seconds}s` : `${minutes}m`;
  }

  private static stripToolPrefix(rawName: string): string {
    let name = (rawName || '').trim();
    if (name.startsWith('default_api:')) {
      name = name.substring('default_api:'.length);
    }
    if (name.startsWith('functions.') || name.startsWith('functions:')) {
      name = name.substring('functions.'.length);
    }
    if (name.startsWith('mcp__')) {
      const lastSep = name.lastIndexOf('__');
      if (lastSep > 4) name = name.substring(lastSep + 2);
    }
    if (name.startsWith('mcp_kompile_')) {
      name = name.substring('mcp_kompile_'.length);
    }
    if (name.startsWith('kompile_') || name.startsWith('kompile:')) {
      name = name.substring('kompile_'.length);
    }
    return name;
  }

  /**
   * The CLI's display name for a tool (TerminalRenderer.prettifyToolName): vendor/MCP prefixes
   * dropped, already-formatted English or camelCase kept, snake_case/kebab-case title-cased,
   * anything else capitalized.
   */
  static prettifyToolName(rawName: string): string {
    const name = MarkdownRendererService.stripToolPrefix(rawName);
    if (!name) return 'unknown';
    const capitalize = (part: string) => part.charAt(0).toUpperCase() + part.substring(1);
    if (name.includes(' ')) return capitalize(name);
    const rest = name.substring(1);
    if (rest !== rest.toLowerCase()) return capitalize(name);
    if (name.includes('_') || name.includes('-')) {
      const parts = name.split(/[_-]+/).filter(part => part);
      if (parts.length > 0) return parts.map(capitalize).join(' ');
    }
    return capitalize(name);
  }

  private static readonly PRIMARY_TOOL_PARAMS: Record<string, string[]> = {
    read: ['file_path', 'path', 'Path'],
    read_file: ['file_path', 'path', 'Path'],
    view_file: ['AbsolutePath', 'file_path', 'path'],
    read_batch: ['files'],
    write: ['file_path', 'path', 'Path'],
    write_file: ['file_path', 'path', 'Path'],
    write_to_file: ['TargetFile', 'file_path', 'path'],
    edit: ['file_path', 'path', 'Path'],
    edit_file: ['file_path', 'path', 'Path'],
    edit_batch: ['edits'],
    edit_patch: ['patches'],
    patch: ['file_path', 'path'],
    glob: ['pattern', 'Pattern'],
    find_by_name: ['Pattern', 'pattern', 'SearchDirectory'],
    grep: ['pattern', 'path'],
    grep_search: ['Query', 'pattern', 'SearchPath', 'path'],
    grep_batch: ['queries'],
    bash: ['command', 'cmd'],
    exec_command: ['cmd', 'command'],
    shell_command: ['command', 'cmd'],
    run_command: ['CommandLine', 'command'],
    list: ['path', 'DirectoryPath'],
    list_dir: ['DirectoryPath', 'path'],
    webfetch: ['url'],
    websearch: ['query'],
    search_web: ['query'],
    task: ['agent_type', 'description'],
    multi_task: ['description'],
    quorum_task: ['description'],
    toolsearch: ['query'],
    code_search: ['query'],
    code_graph: ['query'],
    rag_search: ['query'],
    graph_search: ['query'],
    memory: ['query', 'key', 'action'],
    explore: ['query'],
    agent: ['description'],
    browser: ['url', 'action'],
    process: ['action', 'process_id', 'description', 'command'],
    process_log: ['action', 'process_id', 'pattern', 'query'],
    todowrite: ['action', 'subject', 'task_id', 'status'],
    todoread: ['action'],
    edit_coordinator: ['action', 'file_path', 'process_id', 'agent_name']
  };

  private static readonly SENSITIVE_TOOL_PARAMS = new Set([
    'api_key', 'apikey', 'authorization', 'cookie', 'credential',
    'password', 'private_key', 'secret', 'token'
  ]);

  private static readonly VERBOSE_TOOL_PARAMS = new Set([
    'body', 'config_json', 'content', 'new_string', 'old_string', 'patch', 'prompt',
    'replacement', 'target', 'toolsummary'
  ]);

  /**
   * Compact CLI-style action line derived from raw tool input (matching TerminalRenderer.prettifyToolInput)
   * when the backend did not supply a pre-formatted detail.action (e.g. running tools or polled/3rd-party chats).
   */
  static prettifyToolInput(rawName: string, rawInput: string | undefined, maxLen = 96): string | undefined {
    const trimmed = (rawInput || '').trim();
    if (!trimmed || trimmed === '{}') return undefined;
    const truncate = (text: string): string => {
      const single = text.replace(/\s+/g, ' ').trim();
      return single.length <= maxLen ? single : single.substring(0, Math.max(1, maxLen - 1)) + '…';
    };
    if (!trimmed.startsWith('{')) {
      return truncate(trimmed);
    }
    try {
      const parsed = JSON.parse(trimmed);
      if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) {
        return truncate(trimmed);
      }
      const obj = parsed as Record<string, unknown>;
      const cleanName = MarkdownRendererService.stripToolPrefix(rawName).toLowerCase();
      const summarizeVal = (key: string, val: unknown): string => {
        if (MarkdownRendererService.SENSITIVE_TOOL_PARAMS.has(key.toLowerCase())) return '[redacted]';
        if (val == null) return '';
        if (typeof val === 'string') return val.replace(/\s+/g, ' ').trim();
        if (typeof val === 'number' || typeof val === 'boolean') return String(val);
        if (Array.isArray(val)) return `${val.length} item${val.length === 1 ? '' : 's'}`;
        return '';
      };

      const primaryKeys = MarkdownRendererService.PRIMARY_TOOL_PARAMS[cleanName];
      if (primaryKeys) {
        const parts: string[] = [];
        for (const key of primaryKeys) {
          if (obj[key] !== undefined && obj[key] !== null) {
            const valStr = summarizeVal(key, obj[key]);
            if (valStr) {
              if (parts.length > 0 && (cleanName === 'grep' || cleanName === 'grep_search') && (key === 'path' || key === 'SearchPath')) {
                parts[parts.length - 1] = `${parts[parts.length - 1]} in ${valStr}`;
              } else {
                parts.push(valStr);
              }
            }
          }
        }
        if (parts.length > 0) return truncate(parts.join(' · '));
      }

      if (typeof obj['toolSummary'] === 'string' && obj['toolSummary'].trim()) {
        return truncate(obj['toolSummary']);
      }

      const fallback: string[] = [];
      for (const [key, val] of Object.entries(obj)) {
        if (MarkdownRendererService.VERBOSE_TOOL_PARAMS.has(key.toLowerCase())) continue;
        const valStr = summarizeVal(key, val);
        if (!valStr) continue;
        fallback.push(`${key}=${valStr}`);
        if (fallback.join(', ').length > maxLen) break;
      }
      return fallback.length > 0 ? truncate(fallback.join(', ')) : undefined;
    } catch {
      return truncate(trimmed);
    }
  }

  /** Each run highlighted whole, so block comments and strings spanning lines stay intact. */
  private highlightRuns(section: ToolCallSection): string {
    return (section.runs || []).map(run => {
      const text = run.text ?? '';
      const language = this.runLanguage(run);
      if (language) {
        try {
          return hljs.highlight(text, { language, ignoreIllegals: true }).value;
        } catch {
          // Not in this highlight.js build: show the run plain.
        }
      }
      return this.escapeHtml(text);
    }).join('\n');
  }

  /** Diff lines colored by prefix, as the CLI's colorDiffLine does; diff text is not highlighted. */
  private diffHtml(section: ToolCallSection): string {
    return (section.runs || []).map(run => run.text ?? '').join('\n').split('\n')
      .map(line => `<span class="${MarkdownRendererService.diffLineClass(line)}">${this.escapeHtml(line)}</span>`)
      .join('\n');
  }

  private static diffLineClass(line: string): string {
    if (line.startsWith('+++') || line.startsWith('---') || line.startsWith('@@') || line.startsWith('***')) {
      return 'diff-meta';
    }
    if (line.startsWith('+')) return 'diff-add';
    if (line.startsWith('-')) return 'diff-del';
    return 'diff-ctx';
  }

  /**
   * highlight.js language for a run, resolved in the CLI's order: the hint as a fence tag, then
   * as a file name (whole name, then extension), then the CLI's family. Undefined = plain.
   */
  private runLanguage(run: ToolCallRun): string | undefined {
    const hint = (run.file || '').trim().toLowerCase();
    if (hint) {
      if (MarkdownRendererService.highlightable(hint)) return hint;
      const base = hint.substring(Math.max(hint.lastIndexOf('/'), hint.lastIndexOf('\\')) + 1);
      const dot = base.lastIndexOf('.');
      for (const name of [base, dot >= 0 ? base.substring(dot + 1) : '']) {
        const mapped = MarkdownRendererService.FILE_LANGUAGES.get(name);
        if (mapped) return mapped;
        if (MarkdownRendererService.highlightable(name)) return name;
      }
    }
    return run.family ? MarkdownRendererService.FAMILY_LANGUAGES.get(run.family) : undefined;
  }

  /** A language highlight.js styles. Plain text counts as none, so the CLI's family still applies. */
  private static highlightable(name: string): boolean {
    const language = name ? hljs.getLanguage(name) : undefined;
    return !!language && language !== hljs.getLanguage('plaintext');
  }

  /**
   * Render a markdown string to DOMPurify-sanitized HTML.
   * Returns a plain string (not SafeHtml) — callers that need SafeHtml must
   * call sanitizeAndTrust() on the result or use renderMarkdownSafe() directly.
   */
  renderMarkdown(text: string): string {
    if (!text) return '';

    try {
      const result = this.markedInstance.parse(text);
      // marked.parse can return string or Promise<string>; we only use sync mode
      const raw = typeof result === 'string' ? result : this.escapeHtml(text);
      return DOMPurify.sanitize(raw, DOMPURIFY_CONFIG) as unknown as string;
    } catch (e) {
      // Fallback: escape and wrap in <p>
      return `<p>${this.escapeHtml(text)}</p>`;
    }
  }

  /**
   * Render markdown and return the result as Angular SafeHtml in one step.
   * Prefer this over calling renderMarkdown() + sanitizeAndTrust() separately
   * when both operations are needed together.
   */
  renderMarkdownSafe(text: string): SafeHtml {
    return this.sanitizeAndTrust(this.renderMarkdown(text));
  }

  /**
   * Render inline markdown (no block-level elements).
   */
  renderInline(text: string): string {
    if (!text) return '';
    try {
      const result = this.markedInstance.parseInline(text);
      if (typeof result === 'string') {
        return result;
      }
      return this.escapeHtml(text);
    } catch {
      return this.escapeHtml(text);
    }
  }

  /**
   * Escape HTML special characters.
   */
  escapeHtml(text: string): string {
    const div = document.createElement('div');
    div.appendChild(document.createTextNode(text));
    return div.innerHTML;
  }
}
