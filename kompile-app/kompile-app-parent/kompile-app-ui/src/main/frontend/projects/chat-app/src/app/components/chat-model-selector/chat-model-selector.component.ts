import { ChangeDetectorRef, Component, EventEmitter, Input, NgZone, OnChanges, OnDestroy, OnInit, Output, SimpleChanges, ViewChild, ElementRef } from '@angular/core';
import { CommonModule } from '@angular/common';
import { FormsModule } from '@angular/forms';
import { Subscription } from 'rxjs';
import { CommandEventData, CommandModelEntry, CommandOutcome } from '@shared/models/api-models';
import { LocalAgentChatService } from '@shared/services/local-agent-chat.service';
import { suggestedCliAuthProvider } from '../cli-terminal-console/cli-terminal-console.component';

export interface ChatSessionMetadata {
  source?: string | null;
  sourceDisplayName?: string | null;
  framework?: string | null;
  provider?: string | null;
  model?: string | null;
  thinkingLevel?: string | null;
  route?: string | null;
  gitBranch?: string | null;
}

/** The former configuration-dialog model picker, kept on the conversation surface. */
@Component({
  selector: 'app-chat-model-selector',
  standalone: true,
  imports: [CommonModule, FormsModule],
  template: `
    <div class="model-selectors" aria-label="Chat model configuration">
      <label>Vendor
        <select aria-label="Model vendor" data-testid="model-vendor-select"
          [ngModel]="selectedVendor" (ngModelChange)="pickVendor($event)"
          [disabled]="busy || loading || !vendors().length">
          <option *ngIf="!vendors().length" [value]="selectedVendor">{{ selectedVendorDisplay() || modelMenu?.provider || 'No vendor available' }}</option>
          <option *ngIf="vendors().length && selectedVendor && !vendorListed()" [value]="selectedVendor">{{ selectedVendorDisplay() }}</option>
          <option *ngFor="let vendor of vendors(); trackBy: byVendor" [value]="vendor.vendor">{{ vendor.display || vendor.vendor }}</option>
        </select>
      </label>
      <label>Model
        <select #modelSelect aria-label="Chat model" data-testid="chat-model-select"
          [ngModel]="modelChoice" (ngModelChange)="selectModel($event)"
          [disabled]="busy || loading || !modelMenu">
          <option *ngIf="!currentListed()" [value]="currentModel()">{{ currentModel() || 'Select model…' }}</option>
          <option *ngFor="let model of models(); trackBy: byId" [value]="model.id">{{ model.display || model.id }}</option>
        </select>
      </label>
      <!-- Always shown: a route without effort levels says so (and why, in the note) instead of hiding the control. -->
      <label>Thinking / effort
        <select aria-label="Thinking effort" data-testid="chat-thinking-select"
          [ngModel]="thinkingChoice" (ngModelChange)="selectThinking($event)"
          [disabled]="busy || loading || !thinkingMenu?.supported || selectedVendor !== currentVendor()">
          <option *ngIf="!thinkingMenu?.thinkingOptions?.length && !thinkingChoice" value="">{{ loading ? 'Loading…' : 'Not offered' }}</option>
          <option *ngIf="thinkingChoice && !thinkingListed()" [value]="thinkingChoice">{{ thinkingChoice }}</option>
          <option *ngFor="let option of thinkingMenu?.thinkingOptions; trackBy: byValue" [value]="option.value">{{ option.label }}</option>
        </select>
      </label>
      <span *ngIf="thinkingMenu?.note">{{ thinkingMenu?.note }}</span>
      <span *ngIf="modelMenu?.note && !loading" role="status" data-testid="model-catalog-note">{{ modelMenu?.note }}</span>
      <button *ngIf="!loading && disconnectedAuthProvider !== null && authRequested.observed"
        type="button" class="auth-action-btn" data-testid="model-catalog-auth-btn"
        (click)="requestAuth()" [disabled]="busy"
        [title]="'Open Provider Accounts & Sign-In' + (disconnectedAuthProvider ? ' for ' + disconnectedAuthProvider : '')">
        {{ disconnectedAuthProvider ? 'Sign in (' + disconnectedAuthProvider + ')' : 'Sign in' }}
      </button>
      <button type="button" (click)="refreshModels()" [disabled]="busy || loading" aria-label="Refresh model catalog">↻</button>
      <span *ngIf="loading" role="status">Loading models…</span>
      <span *ngIf="loadError" role="alert">{{ loadError }}</span>
    </div>
  `,
  styles: [`
    :host { display: block; flex-shrink: 0; }
    .model-selectors { display: flex; align-items: center; flex-wrap: wrap; gap: 4px 8px;
      padding: 2px 6px; background: transparent; border-top: 0;
      color: var(--text-secondary); font-size: .78em; }
    label { display: flex; align-items: center; gap: 5px; font-weight: 600; min-width: 0; }
    select, input, button { background: var(--bg-body); color: var(--text-primary);
      border: 1px solid var(--border-color); border-radius: 6px; padding: 2px 6px; font-size: inherit; }
    select { min-width: 100px; max-width: 220px; }
    select:focus-visible, input:focus-visible, button:focus-visible { outline: 2px solid var(--color-primary, #1976d2); }
    button { cursor: pointer; }
    :disabled { opacity: .6; cursor: default; }
    [role=alert] { color: var(--status-error-text, #c62828); }
    @media (max-width: 600px) {
      .model-selectors { padding: 6px 10px; gap: 6px; }
      label { width: 100%; } select { flex: 1; min-width: 0; max-width: 100%; }
    }
  `]
})
export class ChatModelSelectorComponent implements OnInit, OnChanges, OnDestroy {
  /** How often the selector re-reads the chat's route, so changes made elsewhere show up. */
  static readonly POLL_MS = 15000;
  @Input() sessionId?: string;
  @Input() workingDirectory?: string;
  @Input() busy = false;
  /** False while hosted in a hidden workspace tab: skip initial/periodic config probes until shown. */
  @Input() active = true;
  /** Only this conversation's outcomes; never the shared cross-pane command bus. */
  @Input() outcome: CommandOutcome | null = null;
  /** Session metadata read from the active conversation transcript (including 3rd-party vendor sessions). */
  @Input() sessionMetadata: ChatSessionMetadata | null = null;
  /** True when viewing a 3rd-party vendor session (e.g. Claude Code, Codex, Gemini, OpenCode, Agy, Pi). */
  @Input() isThirdPartySession = false;
  /** Launch framework recorded on the workspace chat (e.g. 'claude', 'codex', 'agy', 'standard'). */
  @Input() workspaceFramework: string | null = null;
  /** Native 3rd-party source recorded on the workspace chat (e.g. 'claude-code', 'codex', 'agy'). */
  @Input() nativeSource: string | null = null;
  @Output() modelSelected = new EventEmitter<string>();
  @Output() thinkingSelected = new EventEmitter<string>();
  @Output() authRequested = new EventEmitter<string>();
  @Output() routeChanged = new EventEmitter<{ vendor?: string; vendorDisplay?: string; model?: string; thinking?: string }>();
  thinkingMenu: CommandEventData | null = null;
  thinkingChoice = '';
  @ViewChild('modelSelect') private modelSelect?: ElementRef<HTMLSelectElement>;

  modelMenu: CommandEventData | null = null;
  selectedVendor = '';
  modelChoice = '';
  loading = false;
  loadError: string | null = null;
  private pendingRefresh = false;
  private userBrowsedVendor = false;
  private request?: Subscription;
  private pollRequest?: Subscription;
  private pollTimer?: ReturnType<typeof setInterval>;

  /** The chat view hosting this selector is OnPush, so a catalog that arrives later must mark it for check. */
  constructor(private readonly agentChat: LocalAgentChatService, private readonly zone: NgZone,
              private readonly cdr: ChangeDetectorRef) {}

  ngOnInit(): void {
    // The timer lives outside Angular so a standing interval never keeps the app from settling;
    // only enter the zone when the selector is active, visible, and eligible to poll.
    this.zone.runOutsideAngular(() => {
      this.pollTimer = setInterval(() => {
        if (!this.canPoll()) return;
        this.zone.run(() => this.poll());
      }, ChatModelSelectorComponent.POLL_MS);
    });
  }

  ngOnChanges(changes: SimpleChanges): void {
    // A finished turn may have changed the route (a /model or /thinking typed in the chat).
    if (changes['busy'] && changes['busy'].previousValue && !this.busy
      && !changes['sessionId'] && !changes['workingDirectory'] && !changes['outcome']) this.poll();
    if (changes['sessionId'] || changes['workingDirectory']) {
      this.modelMenu = null;
      this.thinkingMenu = null;
      this.thinkingChoice = '';
      this.selectedVendor = '';
      this.modelChoice = '';
      this.userBrowsedVendor = false;
      this.applyThirdPartyMetadata();
      if (this.active) {
        this.pendingRefresh = false;
        this.refreshModels();
      } else {
        this.pendingRefresh = true;
      }
    } else if (changes['active'] && this.active && (this.pendingRefresh || (!this.modelMenu && !this.loading))) {
      this.pendingRefresh = false;
      this.refreshModels();
    } else if (changes['outcome'] && this.outcome) {
      // Applied outcomes carry state without a catalog. Failed selections also
      // reload so the dropdown never presents a rejected choice as applied.
      if (!this.outcome.ok || this.outcome.data?.state?.model || this.outcome.data?.menu === 'thinking') {
        if (this.active) this.fetchModels();
        else this.pendingRefresh = true;
      } else if (this.outcome.data?.menu === 'model') {
        this.request?.unsubscribe();
        this.loading = false;
        this.applyMenu(this.outcome.data);
      }
    }
    if (changes['sessionMetadata'] || changes['isThirdPartySession']
      || changes['workspaceFramework'] || changes['nativeSource']) {
      if (!this.isThirdPartyContext()) {
        this.userBrowsedVendor = false;
        if (this.modelMenu) {
          this.restoreVendor();
        }
      } else {
        this.applyThirdPartyMetadata();
        // When a 3rd-party conversation loads or its workspace framework arrives after an initial
        // non-native menu, automatically poll the backend route so vendor/model/thinking stay live.
        if ((changes['isThirdPartySession'] || changes['workspaceFramework'] || changes['nativeSource'])
          && !changes['sessionId'] && !changes['workingDirectory']
          && this.active && this.sessionId && !this.loading && !this.busy && !this.userBrowsedVendor) {
          if (!this.modelMenu) {
            this.refreshModels();
          } else if (!this.modelMenu.nativeModelSelection) {
            this.poll();
          }
        }
      }
      this.emitRouteState();
      this.cdr.markForCheck();
    }
  }

  ngOnDestroy(): void {
    if (this.pollTimer) clearInterval(this.pollTimer);
    this.request?.unsubscribe();
    this.pollRequest?.unsubscribe();
  }

  byVendor(_: number, vendor: { vendor: string }): string { return vendor.vendor; }
  byId(_: number, model: CommandModelEntry): string { return model.id; }
  byValue(_: number, option: { value: string }): string { return option.value; }

  private canPoll(): boolean {
    return Boolean(
      this.active && this.sessionId && !this.busy && !this.loading && this.modelMenu
      && document.visibilityState !== 'hidden'
      && !this.userBrowsedVendor
      && (this.isThirdPartyMetadataActive() || this.selectedVendor === this.currentVendor())
    );
  }

  /**
   * Quiet re-read of the chat's route: no loading state, so the controls never flicker or close. Skipped while
   * a turn or an explicit load runs, while the page is hidden, and while another vendor is being browsed.
   */
  poll(): void {
    if (!this.canPoll()) return;
    this.pollRequest?.unsubscribe();
    this.pollRequest = this.agentChat.getSessionConfig(this.sessionId, this.workingDirectory).subscribe({
      next: snapshot => {
        if (this.loading || this.busy || snapshot.available === false || !snapshot.model) return;
        this.applyMenu(snapshot.model);
        this.thinkingMenu = snapshot.thinking ?? null;
        this.thinkingChoice = snapshot.thinking?.currentThinking ?? '';
        this.applyThirdPartyMetadata();
        this.emitRouteState();
        this.cdr.markForCheck();
      },
      // A failed background read keeps the last good state; the refresh button reports errors.
      error: () => undefined
    });
  }

  focus(): void { this.modelSelect?.nativeElement.focus(); }

  models(): CommandModelEntry[] { return this.modelMenu?.models ?? []; }
  vendors(): { vendor: string; display?: string; current?: boolean }[] { return this.modelMenu?.vendors ?? []; }
  vendorListed(): boolean { return this.vendors().some(v => v.vendor === this.selectedVendor); }
  thinkingListed(): boolean {
    return Boolean(this.thinkingMenu?.thinkingOptions?.some(option => option.value === this.thinkingChoice));
  }
  selectedVendorDisplay(): string {
    const listed = this.vendors().find(v => v.vendor === this.selectedVendor);
    if (listed) return listed.display || listed.vendor;
    if (this.isThirdPartyMetadataActive()) {
      const resolved = this.resolveThirdPartyVendor();
      if (resolved) return resolved.display;
    }
    return this.selectedVendor;
  }
  currentModel(): string {
    const listed = this.models().find(model => model.current)?.id
      || (this.selectedVendor === this.currentVendor() ? this.modelMenu?.currentModel : '') || '';
    if (this.isThirdPartyMetadataActive()) {
      if (this.modelMenu?.nativeModelSelection && listed) return listed;
      const metaModel = (this.sessionMetadata?.model || '').trim();
      if (metaModel) return metaModel;
    }
    return listed;
  }
  currentListed(): boolean { return this.models().some(model => model.id === this.currentModel()); }

  /** Browsing vendors uses the existing quiet HTTP snapshot, not a chat turn. */
  pickVendor(vendor: string): void {
    if (this.busy || this.loading || vendor === this.selectedVendor) return;
    this.userBrowsedVendor = true;
    this.selectedVendor = vendor;
    this.fetchModels(vendor);
  }

  refreshModels(): void { this.fetchModels(); }

  get disconnectedAuthProvider(): string | null {
    const vendor = this.selectedVendor || this.currentVendor();
    const fromNote = suggestedCliAuthProvider(this.modelMenu?.note, vendor);
    if (fromNote !== null) return fromNote;
    return suggestedCliAuthProvider(this.loadError, vendor);
  }

  requestAuth(): void {
    const provider = this.disconnectedAuthProvider;
    if (provider === null) return;
    this.authRequested.emit(provider);
  }

  /** Reuse the same vendor-scoped /model argument as the former dialog; ids come only from the live catalog. */
  selectModel(modelId: string): void {
    if (!modelId || this.busy || this.loading || !this.models().some(model => model.id === modelId)) return;
    // Native frameworks are vendors too: "<framework>:<model>" switches the chat's framework.
    const browsingOtherVendor = this.selectedVendor && this.selectedVendor !== this.currentVendor();
    this.userBrowsedVendor = true;
    this.modelChoice = modelId;
    this.emitRouteState();
    this.modelSelected.emit(browsingOtherVendor ? this.selectedVendor + ':' + modelId : modelId);
  }

  selectThinking(value: string): void {
    if (this.busy || this.loading || !this.thinkingMenu?.supported
      || this.selectedVendor !== this.currentVendor()
      || !this.thinkingMenu.thinkingOptions?.some(option => option.value === value)) return;
    this.userBrowsedVendor = true;
    this.thinkingChoice = value;
    this.emitRouteState();
    this.thinkingSelected.emit(value);
  }

  currentVendor(): string {
    return this.modelMenu?.vendors?.find(vendor => vendor.current)?.vendor
      || this.modelMenu?.currentVendor || this.modelMenu?.provider || '';
  }

  private static readonly NATIVE_SOURCE_TO_FRAMEWORK: Record<string, string> = {
    'claude-code': 'claude',
    'codex': 'codex',
    'gemini': 'gemini',
    'qwen': 'qwen',
    'opencode': 'opencode',
    'pi': 'pi',
    'agy': 'agy'
  };
  private static readonly NATIVE_FRAMEWORK_LABELS: Record<string, string> = {
    'claude': 'Claude Code',
    'codex': 'Codex',
    'gemini': 'Gemini CLI',
    'qwen': 'Qwen Code',
    'opencode': 'OpenCode',
    'pi': 'Pi',
    'agy': 'Antigravity'
  };

  private isThirdPartyContext(): boolean {
    return this.isThirdPartySession || Boolean((this.nativeSource || '').trim());
  }

  private isThirdPartyMetadataActive(): boolean {
    return this.isThirdPartyContext()
      && !this.userBrowsedVendor
      && Boolean(this.sessionMetadata || (this.workspaceFramework || '').trim() || (this.nativeSource || '').trim());
  }

  private normalizeNativeFramework(value: string | null | undefined): string | null {
    const trimmed = (value || '').trim().toLowerCase();
    if (!trimmed || trimmed === 'kompile' || trimmed === 'standard') return null;
    return ChatModelSelectorComponent.NATIVE_SOURCE_TO_FRAMEWORK[trimmed] || trimmed;
  }

  private findListedVendor(candidate: string): { vendor: string; display?: string; current?: boolean } | undefined {
    const lower = candidate.toLowerCase();
    const label = ChatModelSelectorComponent.NATIVE_FRAMEWORK_LABELS[lower]?.toLowerCase();
    return this.vendors().find(v => {
      const vendorId = v.vendor.toLowerCase();
      const display = (v.display || '').toLowerCase();
      const displayBase = display.includes(' (') ? display.slice(0, display.indexOf(' (')).trim() : display;
      return vendorId === lower
        || display === lower
        || displayBase === lower
        || (label !== undefined && (display === label || displayBase === label));
    });
  }

  private resolveThirdPartyVendor(): { id: string; display: string } | null {
    const meta = this.sessionMetadata;
    const explicitFramework = (this.workspaceFramework || meta?.framework || '').trim().toLowerCase();
    const isExplicitStandard = explicitFramework === 'standard';

    // Prefer the workspace chat's native framework (claude, codex, agy, gemini, qwen, opencode, pi)
    // before any underlying API provider so e.g. Claude Code selects 'claude', not 'anthropic'.
    const frameworkCandidates: string[] = [];
    const addUnique = (value: string | null | undefined): void => {
      const trimmed = (value || '').trim();
      if (!trimmed || trimmed.toLowerCase() === 'kompile' || trimmed.toLowerCase() === 'standard') return;
      if (!frameworkCandidates.some(item => item.toLowerCase() === trimmed.toLowerCase())) {
        frameworkCandidates.push(trimmed);
      }
    };
    if (!isExplicitStandard) {
      addUnique(this.normalizeNativeFramework(this.workspaceFramework));
      addUnique(this.normalizeNativeFramework(meta?.framework));
      addUnique(this.normalizeNativeFramework(this.nativeSource));
      addUnique(this.normalizeNativeFramework(meta?.source));
      addUnique(this.nativeSource);
      addUnique(meta?.source);
    }
    for (const candidate of frameworkCandidates) {
      const match = this.findListedVendor(candidate);
      if (match) {
        return { id: match.vendor, display: match.display || match.vendor };
      }
    }
    if (isExplicitStandard) {
      const provider = (meta?.provider || '').trim();
      if (provider && provider.toLowerCase() !== 'kompile') {
        const match = this.findListedVendor(provider);
        if (match) {
          return { id: match.vendor, display: match.display || match.vendor };
        }
        return { id: provider, display: provider };
      }
    }
    const fallbackId = frameworkCandidates[0]
      || this.normalizeNativeFramework(this.nativeSource)
      || this.normalizeNativeFramework(meta?.source)
      || (meta?.provider || '').trim();
    if (!fallbackId || fallbackId.toLowerCase() === 'kompile') return null;
    const lower = fallbackId.toLowerCase();
    const display = (meta?.sourceDisplayName || '').trim()
      || ChatModelSelectorComponent.NATIVE_FRAMEWORK_LABELS[lower]
      || fallbackId;
    return { id: fallbackId, display };
  }

  private applyThirdPartyMetadata(): void {
    if (!this.isThirdPartyMetadataActive()) return;
    const meta = this.sessionMetadata;
    // When the backend already resolved this chat's authoritative passthrough framework,
    // preserve that framework (including after a user switches frameworks) rather than
    // overwriting it with static transcript metadata.
    if (this.modelMenu?.nativeModelSelection && this.currentVendor()) {
      this.selectedVendor = this.currentVendor();
    } else {
      const resolvedVendor = this.resolveThirdPartyVendor();
      if (resolvedVendor) {
        this.selectedVendor = resolvedVendor.id;
      }
    }
    const backendModel = this.modelMenu?.nativeModelSelection
      ? (this.models().find(m => m.current)?.id || this.modelMenu?.currentModel || '').trim()
      : '';
    const metaModel = (meta?.model || '').trim();
    if (!backendModel && metaModel) {
      this.modelChoice = metaModel;
    }
    const backendThinking = (this.thinkingMenu?.currentThinking || '').trim();
    const metaThinking = (meta?.thinkingLevel || '').trim();
    if (!backendThinking && metaThinking) {
      this.thinkingChoice = metaThinking;
    }
  }

  private emitRouteState(): void {
    const vendor = this.selectedVendor || this.currentVendor() || undefined;
    const vendorEntry = this.vendors().find(v => v.vendor === vendor);
    const model = this.modelChoice || this.currentModel() || undefined;
    const thinking = this.thinkingChoice || this.thinkingMenu?.currentThinking || undefined;
    if (vendor || model || thinking) {
      this.routeChanged.emit({
        vendor,
        vendorDisplay: vendorEntry?.display || this.selectedVendorDisplay() || vendor,
        model,
        thinking
      });
    }
  }

  private applyMenu(menu: CommandEventData, vendor?: string): void {
    this.modelMenu = menu;
    this.selectedVendor = vendor || menu.vendor || this.currentVendor();
    this.modelChoice = this.currentModel();
    this.applyThirdPartyMetadata();
    this.emitRouteState();
  }

  private restoreVendor(): void {
    this.selectedVendor = this.modelMenu?.vendor || this.currentVendor();
    this.modelChoice = this.currentModel();
    this.thinkingChoice = this.thinkingMenu?.currentThinking ?? '';
    this.applyThirdPartyMetadata();
  }

  private fetchModels(vendor?: string): void {
    // Cancel the previous context's request when switching conversations; an explicit load supersedes a poll.
    this.request?.unsubscribe();
    this.pollRequest?.unsubscribe();
    this.loading = true;
    this.loadError = null;
    this.request = this.agentChat.getSessionConfig(this.sessionId, this.workingDirectory, vendor).subscribe({
      next: snapshot => {
        this.loading = false;
        if (snapshot.available === false || !snapshot.model) {
          this.loadError = snapshot.status || 'Model configuration is unavailable.';
          this.restoreVendor();
        } else {
          this.applyMenu(snapshot.model, vendor);
          this.thinkingMenu = snapshot.thinking ?? null;
          this.thinkingChoice = snapshot.thinking?.currentThinking ?? '';
          this.applyThirdPartyMetadata();
          this.emitRouteState();
        }
        this.cdr.markForCheck();
      },
      error: () => {
        this.loading = false;
        this.loadError = 'Could not load model catalog. Retry with refresh.';
        this.restoreVendor();
        this.cdr.markForCheck();
      }
    });
  }
}
