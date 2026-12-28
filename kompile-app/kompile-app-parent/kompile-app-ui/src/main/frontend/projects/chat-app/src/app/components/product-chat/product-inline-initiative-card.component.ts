import { Component, Input, OnChanges, OnDestroy } from '@angular/core';
import { ToolPresentation } from '@shared/models/api-models';
import { ToolPresentationRegistration, validateToolPresentation } from '@shared/services/markdown-renderer.service';

const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/;
interface TrackerEntry { name: string; total: number; player: boolean; turn: number; }
interface TrackerBinding {
  campaignId: number; trackerId: number; runtimeId: string;
  round: number; currentTurn: number; entries: TrackerEntry[];
}

function trackerData(data: Readonly<Record<string, unknown>>): boolean {
  const keys = ['campaignId', 'trackerId', 'runtimeId', 'round', 'currentTurn', 'entries'];
  if (Object.keys(data).length !== keys.length || !keys.every(k => Object.prototype.hasOwnProperty.call(data, k))) return false;
  if (typeof data['campaignId'] !== 'number' || !Number.isSafeInteger(data['campaignId']) || data['campaignId'] < 1) return false;
  if (typeof data['trackerId'] !== 'number' || !Number.isSafeInteger(data['trackerId']) || data['trackerId'] < 1) return false;
  if (typeof data['runtimeId'] !== 'string' || !UUID.test(data['runtimeId'])) return false;
  if (typeof data['round'] !== 'number' || !Number.isSafeInteger(data['round']) || data['round'] < 1) return false;
  if (typeof data['currentTurn'] !== 'number' || !Number.isSafeInteger(data['currentTurn']) || data['currentTurn'] < 0) return false;
  if (!Array.isArray(data['entries']) || (data['entries'] as unknown[]).length === 0
    || (data['entries'] as unknown[]).length > 64) return false;
  return (data['entries'] as unknown[]).every(item => {
    if (!item || typeof item !== 'object') return false;
    const e = item as Record<string, unknown>;
    return typeof e['name'] === 'string' && e['name'].length > 0 && e['name'].length <= 128
      && typeof e['total'] === 'number' && Number.isSafeInteger(e['total'])
      && typeof e['player'] === 'boolean'
      && typeof e['turn'] === 'number' && Number.isSafeInteger(e['turn']);
  });
}

export const PRODUCT_INLINE_INITIATIVE_REGISTRATIONS: readonly ToolPresentationRegistration[] = Object.freeze([
  Object.freeze({ kind: 'elthoria.initiative-tracker', serverId: 'elthoria', toolName: 'show_initiative_tracker', validateData: trackerData })
]);

let nextCard = 0;

/** Read-only initiative order for CURRENT combat; live state, not a historical snapshot. */
@Component({
  selector: 'app-product-inline-initiative-card', standalone: false,
  template: `
    <section class="inline-initiative-card" aria-label="Live read-only initiative tracker" data-testid="inline-initiative-card"
      [attr.data-presentation-id]="presentationId">
      <header>
        <strong>Initiative · Round {{ binding?.round ?? '—' }}</strong>
        <span *ngIf="binding" class="turn-marker">Turn {{ binding.currentTurn + 1 }} of {{ binding.entries.length }}</span>
      </header>
      <p role="status" *ngIf="!binding">Tracker unavailable: invalid binding. No game command was sent.</p>
      <ol *ngIf="binding" class="initiative-list">
        <li *ngFor="let entry of binding.entries; let i = index"
          [class.current]="i === binding.currentTurn" [class.player]="entry.player">
          <span class="init-total">{{ entry.total }}</span>
          <span class="init-name">{{ entry.name }}</span>
          <span class="init-badge" *ngIf="entry.player">PC</span>
          <span class="init-now" *ngIf="i === binding.currentTurn">◀ acting</span>
        </li>
      </ol>
      <p class="hint">Live read-only order. Turn advancement requires an explicit GM command.</p>
    </section>
  `,
  styles: [`
    :host { display: block; }
    .inline-initiative-card {
      border: 1px solid var(--border-color);
      border-radius: var(--radius-lg, 12px);
      padding: 12px 14px;
      background: var(--bg-surface);
      color: var(--text-primary);
      box-shadow: var(--shadow-sm);
    }
    header {
      display: flex;
      justify-content: space-between;
      align-items: baseline;
      margin-bottom: 8px;
      padding-bottom: 6px;
      border-bottom: 1px solid var(--border-color);
    }
    .turn-marker {
      font-size: 0.78rem;
      font-family: var(--font-family-monospace, monospace);
      color: var(--text-secondary);
    }
    .initiative-list { list-style: none; margin: 0; padding: 0; display: flex; flex-direction: column; gap: 4px; }
    .initiative-list li {
      display: flex;
      align-items: center;
      gap: 8px;
      padding: 6px 10px;
      border-radius: var(--radius-md, 8px);
      background: var(--bg-surface-elevated);
      border: 1px solid transparent;
    }
    .initiative-list li.current {
      background: var(--status-info-bg);
      border-color: var(--status-info-border);
      font-weight: 600;
    }
    .init-total {
      min-width: 2.2rem;
      text-align: right;
      font-variant-numeric: tabular-nums;
      font-family: var(--font-family-monospace, monospace);
      color: var(--color-primary);
      font-weight: 600;
    }
    .init-name { flex: 1; color: var(--text-primary); }
    .init-badge {
      font-size: 0.7rem;
      font-weight: 600;
      color: var(--status-info-text);
      background: var(--status-info-bg);
      border: 1px solid var(--status-info-border);
      border-radius: var(--radius-full, 9999px);
      padding: 1px 7px;
    }
    .init-now { font-size: 0.78rem; color: var(--status-warning-text); font-weight: 600; }
    .hint { margin: 8px 0 0; font-size: 0.74rem; color: var(--text-tertiary); }
  `]
})
export class ProductInlineInitiativeCardComponent implements OnChanges, OnDestroy {
  @Input() presentation?: ToolPresentation;
  @Input() sessionId = '';
  @Input() runIdle = false;
  binding: TrackerBinding | undefined;
  presentationId = '';
  private readonly cardId = `initiative-${++nextCard}`;
  private destroyed = false;

  ngOnChanges(): void {
    if (this.destroyed) return;
    const value = this.presentation;
    const validated = validateToolPresentation({ tool: 'show_initiative_tracker', input: '',
      callId: value?.identity?.callId, status: 'completed', ok: true,
      detail: { displayName: '', presentation: value } },
      { sessionId: this.sessionId, registrations: PRODUCT_INLINE_INITIATIVE_REGISTRATIONS });
    this.binding = validated ? validated.data as unknown as TrackerBinding : undefined;
    this.presentationId = validated ? [validated.identity.sessionId, validated.identity.turnId, validated.identity.callId].join(':') : '';
  }

  ngOnDestroy(): void { this.destroyed = true; }
}
