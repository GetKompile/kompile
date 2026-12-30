import { ChangeDetectionStrategy, Component, Input } from '@angular/core';
import { CommonModule } from '@angular/common';
import { HarnessActivity, HarnessActivityEntry, HarnessRunStatus } from '@shared/services/local-agent-chat.service';
import { MarkdownRendererService } from '@shared/services/markdown-renderer.service';

export interface ChatActivity {
  active: boolean;
  label: string;
  tone: 'work' | 'agent' | 'recent';
}
export const IDLE_CHAT_ACTIVITY: ChatActivity = { active: false, label: 'Idle', tone: 'work' };

/** Concise phase label for a live runtime status (e.g. local model disk load, GGUF staging, DSP compile). */
export function runStatusShortLabel(status: HarnessRunStatus | null | undefined): string {
  if (!status || !status.message) return '';
  switch (status.phase) {
    case 'resolving': return 'Bootstrapping model';
    case 'downloading': {
      const pct = typeof status.percent === 'number' && Number.isFinite(status.percent)
        ? Math.max(0, Math.min(100, Math.round(status.percent)))
        : (typeof status.bytesDownloaded === 'number' && typeof status.totalBytes === 'number' && status.totalBytes > 0
          ? Math.max(0, Math.min(100, Math.round((100 * status.bytesDownloaded) / status.totalBytes)))
          : null);
      return pct !== null ? `Downloading model (${pct}%)` : 'Downloading model';
    }
    case 'converting': return 'Converting model';
    case 'evicting': return 'Switching model';
    case 'starting_server': return 'Starting local server';
    case 'loading_model': return 'Loading model';
    case 'compiling': return 'Compiling plan';
    case 'prefilling': return status.message || 'Prefilling prompt';
    case 'evaluating': return 'Processing prompt';
    case 'generating': return 'Generating';
    default: return status.message;
  }
}

/** Live pane state only: saved transcript/tool history is not evidence of running work. */
export function chatActivity(state: {
  streaming: boolean;
  loading?: boolean;
  compacting?: boolean;
  transcriptLoading?: boolean;
  harness?: HarnessActivity | null;
  runStatus?: HarnessRunStatus | null;
  message?: { content: string; isStreaming?: boolean; toolUses?: { tool: string; toolName?: string; detail?: { displayName?: string }; status?: string }[] };
  externalLabel?: string | null;
}): ChatActivity {
  const harness = state.harness;
  const running = (entry: HarnessActivityEntry) =>
    ['RUNNING', 'BACKGROUNDED'].includes(entry.state) && entry.kind !== 'shared' && entry.kind !== 'mcp';
  const processes = (harness?.processes || []).filter(running);
  const children = (harness?.subagents || []).filter(child => child.running && running(child));
  const childIds = new Set(children.map(child => child.id));
  const tasks = (harness?.tasks || []).filter(task => running(task) && !childIds.has(task.id));
  const commands = processes.filter(process => !['judge', 'enforcer'].includes(process.kind || ''));
  const watchers = processes.length - commands.length;
  const counts: string[] = [];
  if (commands.length) counts.push(`${commands.length} process${commands.length === 1 ? '' : 'es'}`);
  if (watchers) counts.push(`${watchers} watcher${watchers === 1 ? '' : 's'}`);
  if (children.length) counts.push(`${children.length} subagent${children.length === 1 ? '' : 's'}`);
  if (tasks.length) counts.push(`${tasks.length} task${tasks.length === 1 ? '' : 's'}`);

  let phase = '';
  if (state.compacting) phase = 'Compacting';
  else if (state.transcriptLoading) phase = 'Loading chat';
  // A backgrounded turn keeps its SSE listener open; that is not foreground work.
  else if (state.streaming && harness?.turnActive !== false) {
    const message = state.message?.isStreaming ? state.message : undefined;
    const tool = message?.toolUses?.filter(call => call.status === 'started').slice(-1)[0];
    const statusLabel = runStatusShortLabel(state.runStatus);
    if (tool) phase = `Running ${MarkdownRendererService.prettifyToolName(tool.detail?.displayName || tool.toolName || tool.tool)}`;
    else if (statusLabel) phase = statusLabel;
    else if (message?.content && (!message.content.startsWith('<thinking>') || message.content.includes('</thinking>'))) phase = 'Responding';
    else phase = 'Thinking';
  } else if (state.loading && harness?.turnActive !== false) phase = 'Working';

  if (!phase && !counts.length) {
    if (state.externalLabel) {
      return { active: true, label: state.externalLabel, tone: 'agent' };
    }
    return IDLE_CHAT_ACTIVITY;
  }
  return { active: true, label: phase ? [phase, ...counts].join(' · ') : `Running ${counts.join(' · ')}`,
    tone: !phase && !commands.length && (children.length > 0 || watchers > 0) ? 'agent' : 'work' };
}

@Component({
  selector: 'app-chat-activity-indicator',
  standalone: true,
  imports: [CommonModule],
  changeDetection: ChangeDetectionStrategy.OnPush,
  template: `<span class="activity" role="status" [class.active]="activity.active"
    [class.agent]="activity.tone === 'agent'" [class.recent]="!activity.active && activity.tone === 'recent'"
    [attr.aria-label]="activity.label" [title]="activity.label">
    <span *ngIf="activity.active" class="spinner" aria-hidden="true"></span>
    <span class="label">{{ activity.label }}</span>
  </span>`,
  styles: [`
    :host { display: inline-block; max-width: 100%; min-width: 0; vertical-align: middle; }
    .activity { display: inline-flex; align-items: baseline; gap: .35em; max-width: 100%;
      font-size: .8rem; line-height: 1.4; color: var(--text-secondary, #888); }
    .active { color: #b77900; }
    .agent { color: #a855f7; }
    .recent { font-size: .72rem; color: var(--text-tertiary, #868e96); opacity: 0.9; }
    .label { white-space: normal; overflow-wrap: anywhere; min-width: 0; }
    .spinner { flex: none; font-family: monospace; }
    /* The same eight braille frames as AnsiConstants.SPINNER_FRAMES in the CLI. */
    .spinner::before { content: '⣋'; animation: cli-spinner .8s step-end infinite; }
    @keyframes cli-spinner {
      0%, 100% { content: '⣋'; } 12.5% { content: '⣙'; } 25% { content: '⣹'; }
      37.5% { content: '⣸'; } 50% { content: '⣼'; } 62.5% { content: '⣴'; }
      75% { content: '⣦'; } 87.5% { content: '⣧'; }
    }
    @media (prefers-reduced-motion: reduce) { .spinner::before { animation: none; } }
  `]
})
export class ChatActivityIndicatorComponent {
  @Input() activity: ChatActivity = IDLE_CHAT_ACTIVITY;
}
