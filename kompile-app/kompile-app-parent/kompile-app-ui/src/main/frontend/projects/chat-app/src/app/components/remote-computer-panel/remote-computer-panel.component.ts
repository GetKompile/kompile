import { CommonModule } from '@angular/common';
import { Component, ElementRef, EventEmitter, Input, OnChanges, OnDestroy, OnInit, Output, SimpleChanges, ViewChild } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { MatButtonModule } from '@angular/material/button';
import { MatIconModule } from '@angular/material/icon';
import { MatSlideToggleModule } from '@angular/material/slide-toggle';
import { MatTooltipModule } from '@angular/material/tooltip';
import {
  ComputerPeerOption,
  ComputerPermissionLevel,
  HarnessComputerService,
  RemoteComputerActionRequest,
  RemoteComputerImage,
  RemoteComputerResponse,
  ReplayEvent,
  ReplayMeta
} from '../../services/harness-computer.service';

export interface CapturedScreenshotAttachment {
  filename: string;
  mimeType: string;
  base64Data: string;
  previewUrl: string;
  size: number;
}

@Component({
  selector: 'app-remote-computer-panel',
  standalone: true,
  imports: [CommonModule, FormsModule, MatButtonModule, MatIconModule, MatSlideToggleModule, MatTooltipModule],
  template: `
    <section class="remote-computer-panel" data-testid="remote-computer-panel">
      <div class="rcp-header">
        <div class="rcp-title">
          <mat-icon>desktop_windows</mat-icon>
          <span>Remote Screen</span>
          <span class="rcp-badge" [class.ok]="status?.available" [class.sandbox]="status?.sandboxed"
            data-testid="remote-computer-status">
            {{ statusLabel }}
          </span>
          <div class="rcp-mode-tabs">
            <button type="button" class="rcp-tab" [class.active]="mode === 'live'" (click)="switchMode('live')"
              data-testid="rcp-tab-live">Live</button>
            <button type="button" class="rcp-tab" [class.active]="mode === 'replay'" (click)="switchMode('replay')"
              data-testid="rcp-tab-replay">Replay</button>
          </div>
        </div>

        <div class="rcp-controls" *ngIf="mode === 'live'">
          <select class="rcp-select rcp-peer-select"
            [ngModel]="peerSelectValue"
            (ngModelChange)="onPeerSelectChange($event)"
            aria-label="Target host or paired peer"
            data-testid="remote-computer-peer-select">
            <option value="">Local host</option>
            <option *ngFor="let p of pairedPeers" [value]="p.name">
              {{ p.name }}{{ p.hostname ? ' (' + p.hostname + ')' : '' }}
            </option>
            <option value="__custom__">Custom peer…</option>
          </select>
          <input *ngIf="customPeerMode" type="text" class="rcp-peer-input" [(ngModel)]="peerName"
            placeholder="Peer name" (keydown.enter)="refreshStatusAndScreenshot()"
            aria-label="Target peer name" data-testid="remote-computer-peer-input">
          <label class="rcp-perm-wrap"
            matTooltip="Agent computer-use tool permission for this chat (applies on next turn)">
            <span class="rcp-perm-label">Agent:</span>
            <select class="rcp-select rcp-perm-select"
              [class.perm-allow]="permissionLevel === 'allow'"
              [class.perm-deny]="permissionLevel === 'deny'"
              [ngModel]="permissionLevel"
              (ngModelChange)="onPermissionChange($event)"
              [disabled]="permissionSaving || !sessionId"
              aria-label="Computer tool permission"
              data-testid="remote-computer-permission-select">
              <option value="ask">Ask</option>
              <option value="allow">Allow</option>
              <option value="deny">Deny</option>
            </select>
          </label>
          <button mat-stroked-button type="button" (click)="takeScreenshot()" [disabled]="busy || liveStreamActive"
            data-testid="remote-computer-screenshot-btn">
            <mat-icon>photo_camera</mat-icon>
            Screenshot
          </button>
          <button mat-stroked-button type="button" (click)="attachCurrentFrame()"
            [disabled]="!currentImage && !liveStreamActive" data-testid="remote-computer-attach-btn"
            matTooltip="Attach current frame to your next chat message">
            <mat-icon>add_photo_alternate</mat-icon>
            Attach
          </button>
          <select class="rcp-select" [(ngModel)]="streamFps" (ngModelChange)="onFpsChange()"
            aria-label="Live stream FPS" data-testid="remote-computer-fps-select">
            <option [ngValue]="2">2 fps</option>
            <option [ngValue]="4">4 fps</option>
            <option [ngValue]="8">8 fps</option>
          </select>
          <mat-slide-toggle [(ngModel)]="liveStreamActive" (ngModelChange)="onLiveStreamToggle($event)"
            data-testid="remote-computer-live-toggle"
            matTooltip="Start persistent MJPEG live video stream">
            Live Feed
          </mat-slide-toggle>
          <mat-slide-toggle [(ngModel)]="recordEnabled" (ngModelChange)="onRecordToggle($event)"
            data-testid="remote-computer-record-toggle"
            matTooltip="Record screenshots, live frames, and actions to Replay">
            Record
          </mat-slide-toggle>
          <mat-slide-toggle [(ngModel)]="interactiveMode" color="warn"
            data-testid="remote-computer-interactive-toggle"
            matTooltip="Enable click/type/key input on the screen">
            Control
          </mat-slide-toggle>
          <button mat-icon-button type="button" (click)="closePanel.emit()" aria-label="Close remote screen"
            data-testid="remote-computer-close-btn">
            <mat-icon>close</mat-icon>
          </button>
        </div>

        <div class="rcp-controls" *ngIf="mode === 'replay'">
          <select class="rcp-select" [(ngModel)]="replaySurfaceFilter"
            (ngModelChange)="refreshReplays()" aria-label="Filter replays by surface"
            data-testid="rcp-replay-surface-select">
            <option value="all">All Surfaces</option>
            <option value="desktop">Desktop</option>
            <option value="browser">Browser</option>
            <option value="phone">Phone</option>
          </select>
          <select class="rcp-select rcp-replay-select" [(ngModel)]="selectedReplayId"
            (ngModelChange)="loadReplay($event)" aria-label="Select replay recording"
            data-testid="rcp-replay-select">
            <option value="">Select recording…</option>
            <option *ngFor="let rec of replays" [value]="rec.recordingId">
              [{{ (rec.surface || 'desktop').toUpperCase() }}] {{ rec.recordingId }} ({{ rec.eventCount || 0 }} steps · {{ rec.uniqueFrames || 0 }} frames)
            </option>
          </select>
          <button mat-stroked-button type="button" (click)="refreshReplays()" [disabled]="replayLoading"
            data-testid="rcp-replay-refresh-btn">Refresh</button>
          <button mat-stroked-button type="button" (click)="exportSelectedReplay('jsonl')"
            [disabled]="!selectedReplayId || replayLoading" data-testid="rcp-replay-export-btn"
            matTooltip="Download recorded trajectory as JSONL">
            <mat-icon>download</mat-icon>
            Export JSONL
          </button>
          <button mat-stroked-button type="button" (click)="attachCurrentReplayFrame()"
            [disabled]="!activeReplayEvent?.frameFile" data-testid="rcp-replay-attach-btn"
            matTooltip="Attach this scrubbed replay frame to chat">
            <mat-icon>add_photo_alternate</mat-icon>
            Attach Frame
          </button>
          <button mat-icon-button type="button" (click)="deleteSelectedReplay()"
            [disabled]="!selectedReplayId" aria-label="Delete recording" matTooltip="Delete recording"
            data-testid="rcp-replay-delete-btn">
            <mat-icon>delete</mat-icon>
          </button>
          <button mat-icon-button type="button" (click)="closePanel.emit()" aria-label="Close remote screen"
            data-testid="remote-computer-close-btn">
            <mat-icon>close</mat-icon>
          </button>
        </div>
      </div>

      <div *ngIf="errorMessage" class="rcp-error" role="alert" data-testid="remote-computer-error">
        {{ errorMessage }}
      </div>

      <!-- LIVE / SCREENSHOT MODE -->
      <ng-container *ngIf="mode === 'live'">
        <div class="rcp-stage" *ngIf="liveStreamActive || currentImage; else emptyStage">
          <div class="rcp-frame" [class.interactive]="interactiveMode"
            (click)="onScreenClick($event, 'click')"
            (dblclick)="onScreenClick($event, 'double_click')"
            (contextmenu)="onScreenContextMenu($event)"
            data-testid="remote-computer-frame">
            <img #liveImg
              [src]="liveStreamActive ? activeStreamUrl : currentImage!.dataUrl"
              (error)="onLiveImgError()"
              alt="Remote screen capture" class="rcp-img" draggable="false">
            <span *ngIf="liveStreamActive" class="rcp-live-pill" data-testid="rcp-live-pill">
              ● LIVE {{ streamFps }}fps{{ recordEnabled ? ' · REC' : '' }}
            </span>
            <span *ngIf="lastClick" class="rcp-crosshair"
              [style.left.%]="lastClick.xPct" [style.top.%]="lastClick.yPct"
              [attr.title]="lastClick.label"></span>
          </div>
          <div class="rcp-meta">
            <span *ngIf="currentImage?.width && currentImage?.height">
              {{ currentImage!.width }}×{{ currentImage!.height }}
            </span>
            <span *ngIf="activeRecordId">· Recording: {{ activeRecordId }}</span>
            <span *ngIf="lastActionMessage">· {{ lastActionMessage }}</span>
          </div>
        </div>

        <ng-template #emptyStage>
          <div class="rcp-empty" data-testid="remote-computer-empty">
            Click <strong>Screenshot</strong> or toggle <strong>Live Feed</strong> to view
            {{ peerName.trim() ? 'peer "' + peerName.trim() + '"' : 'the local desktop / Docker sandbox' }}.
          </div>
        </ng-template>

        <div class="rcp-input-bar" *ngIf="interactiveMode" data-testid="remote-computer-input-bar">
          <input type="text" class="rcp-type-input" [(ngModel)]="typeText"
            placeholder="Type text onto remote screen…" (keydown.enter)="sendTypeText()"
            data-testid="remote-computer-type-input">
          <button mat-stroked-button type="button" (click)="sendTypeText()" [disabled]="busy || !typeText"
            data-testid="remote-computer-type-btn">Type</button>
          <button mat-stroked-button type="button" (click)="sendKey('Return')" [disabled]="busy">Enter</button>
          <button mat-stroked-button type="button" (click)="sendKey('Tab')" [disabled]="busy">Tab</button>
          <button mat-stroked-button type="button" (click)="sendKey('Escape')" [disabled]="busy">Esc</button>
          <button mat-stroked-button type="button" (click)="sendScroll(-3)" [disabled]="busy" title="Scroll up">↑</button>
          <button mat-stroked-button type="button" (click)="sendScroll(3)" [disabled]="busy" title="Scroll down">↓</button>
        </div>
      </ng-container>

      <!-- REPLAY MODE -->
      <ng-container *ngIf="mode === 'replay'">
        <div class="rcp-stage" *ngIf="replayEvents.length > 0; else emptyReplay">
          <div class="rcp-frame" data-testid="rcp-replay-frame">
            <img *ngIf="activeReplayFrameUrl" #replayImg [src]="activeReplayFrameUrl"
              alt="Replay frame" class="rcp-img" draggable="false">
            <span *ngIf="activeReplayCrosshair as ch" class="rcp-crosshair"
              [style.left.%]="ch.xPct" [style.top.%]="ch.yPct" [attr.title]="ch.label"
              data-testid="rcp-replay-crosshair"></span>
          </div>
          <div class="rcp-replay-bar" data-testid="rcp-replay-controls">
            <button mat-icon-button type="button" (click)="stepReplay(-1)" [disabled]="replayIndex <= 0"
              aria-label="Previous step" data-testid="rcp-replay-prev">
              <mat-icon>skip_previous</mat-icon>
            </button>
            <button mat-icon-button type="button" (click)="toggleReplayPlayback()"
              [attr.aria-label]="replayPlaying ? 'Pause replay' : 'Play replay'"
              data-testid="rcp-replay-play">
              <mat-icon>{{ replayPlaying ? 'pause' : 'play_arrow' }}</mat-icon>
            </button>
            <button mat-icon-button type="button" (click)="stepReplay(1)"
              [disabled]="replayIndex >= replayEvents.length - 1" aria-label="Next step"
              data-testid="rcp-replay-next">
              <mat-icon>skip_next</mat-icon>
            </button>
            <input type="range" class="rcp-scrubber" [min]="0" [max]="replayEvents.length - 1"
              [(ngModel)]="replayIndex" (ngModelChange)="onScrub($event)"
              aria-label="Replay timeline scrubber" data-testid="rcp-replay-scrubber">
            <span class="rcp-step-count" data-testid="rcp-replay-step-count">
              {{ replayIndex + 1 }} / {{ replayEvents.length }}
            </span>
            <select class="rcp-select" [(ngModel)]="replaySpeed" (ngModelChange)="restartPlaybackIfRunning()"
              aria-label="Replay speed">
              <option [ngValue]="0.5">0.5×</option>
              <option [ngValue]="1">1×</option>
              <option [ngValue]="2">2×</option>
              <option [ngValue]="4">4×</option>
            </select>
          </div>
          <div class="rcp-meta" *ngIf="activeReplayEvent as ev" data-testid="rcp-replay-caption">
            <strong>[{{ ev.source || 'session' }}] {{ ev.action }}</strong>
            <span *ngIf="ev.x != null && ev.y != null">({{ ev.x }}, {{ ev.y }})</span>
            <span *ngIf="ev.key">· key: {{ ev.key }}</span>
            <span *ngIf="ev.text">· text: "{{ ev.text }}"</span>
            <span *ngIf="ev.output">· {{ ev.output }}</span>
          </div>
        </div>
        <ng-template #emptyReplay>
          <div class="rcp-empty" data-testid="rcp-replay-empty">
            {{ replayLoading ? 'Loading recordings…' : 'No saved replays yet. Run a computer-use chat task or toggle Record in Live mode.' }}
          </div>
        </ng-template>
      </ng-container>
    </section>
  `,
  styles: [`
    .remote-computer-panel {
      border: 1px solid rgba(148, 163, 184, 0.32);
      border-radius: 10px;
      background: rgba(15, 23, 42, 0.04);
      padding: 10px 12px;
      margin-bottom: 10px;
      display: flex;
      flex-direction: column;
      gap: 8px;
    }
    .rcp-header {
      display: flex;
      align-items: center;
      justify-content: space-between;
      gap: 8px;
      flex-wrap: wrap;
    }
    .rcp-title {
      display: inline-flex;
      align-items: center;
      gap: 6px;
      font-weight: 600;
      font-size: 13px;
    }
    .rcp-mode-tabs {
      display: inline-flex;
      border: 1px solid rgba(148, 163, 184, 0.35);
      border-radius: 6px;
      overflow: hidden;
      margin-left: 6px;
    }
    .rcp-tab {
      border: none;
      background: transparent;
      color: inherit;
      font-size: 11px;
      font-weight: 600;
      padding: 3px 9px;
      cursor: pointer;
    }
    .rcp-tab.active {
      background: rgba(37, 99, 235, 0.16);
      color: #1d4ed8;
    }
    .rcp-badge {
      font-size: 11px;
      font-weight: 500;
      padding: 2px 8px;
      border-radius: 999px;
      background: rgba(148, 163, 184, 0.22);
    }
    .rcp-badge.ok {
      background: rgba(16, 185, 129, 0.16);
      color: #047857;
    }
    .rcp-badge.sandbox {
      background: rgba(37, 99, 235, 0.15);
      color: #1d4ed8;
    }
    .rcp-controls {
      display: flex;
      align-items: center;
      gap: 8px;
      flex-wrap: wrap;
    }
    .rcp-peer-input, .rcp-type-input, .rcp-select {
      border: 1px solid rgba(148, 163, 184, 0.4);
      border-radius: 6px;
      padding: 4px 8px;
      font-size: 12px;
      background: transparent;
      color: inherit;
    }
    .rcp-peer-input { width: 140px; }
    .rcp-peer-select { max-width: 190px; }
    .rcp-perm-wrap {
      display: inline-flex;
      align-items: center;
      gap: 4px;
      font-size: 11px;
    }
    .rcp-perm-label {
      opacity: 0.78;
      font-weight: 600;
    }
    .rcp-perm-select.perm-allow {
      border-color: rgba(16, 185, 129, 0.55);
      color: #047857;
      font-weight: 600;
    }
    .rcp-perm-select.perm-deny {
      border-color: rgba(239, 68, 68, 0.55);
      color: #b91c1c;
      font-weight: 600;
    }
    .rcp-replay-select { min-width: 220px; }
    .rcp-type-input { flex: 1; min-width: 160px; }
    .rcp-error {
      font-size: 12px;
      color: #b91c1c;
      background: rgba(239, 68, 68, 0.1);
      border-radius: 6px;
      padding: 6px 8px;
    }
    .rcp-stage {
      display: flex;
      flex-direction: column;
      align-items: flex-start;
      gap: 6px;
    }
    .rcp-frame {
      position: relative;
      display: inline-block;
      max-width: 100%;
      border-radius: 6px;
      overflow: hidden;
      border: 1px solid rgba(148, 163, 184, 0.35);
      background: #0f172a;
    }
    .rcp-frame.interactive {
      cursor: crosshair;
      border-color: rgba(239, 68, 68, 0.65);
    }
    .rcp-img {
      display: block;
      max-width: min(100%, 640px);
      max-height: 360px;
      width: auto;
      height: auto;
    }
    .rcp-live-pill {
      position: absolute;
      top: 8px;
      left: 8px;
      padding: 2px 8px;
      border-radius: 999px;
      background: rgba(220, 38, 38, 0.88);
      color: #fff;
      font-size: 11px;
      font-weight: 600;
      letter-spacing: 0.02em;
      pointer-events: none;
    }
    .rcp-crosshair {
      position: absolute;
      width: 16px;
      height: 16px;
      transform: translate(-50%, -50%);
      border-radius: 50%;
      border: 2px solid #ef4444;
      background: rgba(239, 68, 68, 0.22);
      pointer-events: none;
    }
    .rcp-replay-bar {
      display: flex;
      align-items: center;
      gap: 6px;
      width: 100%;
      max-width: 640px;
    }
    .rcp-scrubber { flex: 1; }
    .rcp-step-count {
      font-size: 11px;
      font-variant-numeric: tabular-nums;
      opacity: 0.8;
    }
    .rcp-meta, .rcp-empty {
      font-size: 12px;
      opacity: 0.82;
    }
    .rcp-input-bar {
      display: flex;
      align-items: center;
      gap: 6px;
      flex-wrap: wrap;
    }
  `]
})
export class RemoteComputerPanelComponent implements OnInit, OnChanges, OnDestroy {
  @Input() sessionId?: string;
  @Input() workspace?: string;
  @Output() attachScreenshot = new EventEmitter<CapturedScreenshotAttachment>();
  @Output() statusChanged = new EventEmitter<RemoteComputerResponse>();
  @Output() permissionChanged = new EventEmitter<ComputerPermissionLevel>();
  @Output() closePanel = new EventEmitter<void>();

  @ViewChild('liveImg') liveImgRef?: ElementRef<HTMLImageElement>;
  @ViewChild('replayImg') replayImgRef?: ElementRef<HTMLImageElement>;

  mode: 'live' | 'replay' = 'live';
  status: RemoteComputerResponse | null = null;
  currentImage: RemoteComputerImage | null = null;
  pairedPeers: ComputerPeerOption[] = [];
  customPeerMode = false;
  peerName = '';
  permissionLevel: ComputerPermissionLevel = 'ask';
  permissionSaving = false;
  typeText = '';
  interactiveMode = false;
  liveStreamActive = false;
  streamFps = 4;
  activeStreamUrl = '';
  recordEnabled = false;
  activeRecordId = '';
  busy = false;
  errorMessage = '';
  lastActionMessage = '';
  lastClick: { xPct: number; yPct: number; label: string } | null = null;

  // Replay state
  replays: ReplayMeta[] = [];
  replaySurfaceFilter: 'all' | 'desktop' | 'browser' | 'phone' = 'all';
  selectedReplayId = '';
  replayEvents: ReplayEvent[] = [];
  replayIndex = 0;
  replayPlaying = false;
  replaySpeed = 1;
  replayLoading = false;

  private playbackTimer: ReturnType<typeof setInterval> | null = null;

  constructor(private computer: HarnessComputerService) {}

  ngOnInit(): void {
    this.refreshStatus();
    this.loadPairedPeers();
    this.refreshPermission();
  }

  ngOnChanges(changes: SimpleChanges): void {
    if ((changes['sessionId'] && !changes['sessionId'].firstChange)
        || (changes['workspace'] && !changes['workspace'].firstChange)) {
      this.refreshPermission();
    }
  }

  ngOnDestroy(): void {
    this.stopLiveStream();
    this.stopReplayPlayback();
  }

  get peerSelectValue(): string {
    if (this.customPeerMode) return '__custom__';
    const trimmed = this.peerName.trim();
    if (!trimmed) return '';
    return this.pairedPeers.some(p => p.name === trimmed) ? trimmed : '__custom__';
  }

  onPeerSelectChange(value: string): void {
    if (value === '__custom__') {
      this.customPeerMode = true;
      return;
    }
    this.customPeerMode = false;
    this.peerName = value;
    this.refreshStatus();
    if (this.liveStreamActive) {
      this.rebuildStreamUrl();
    }
  }

  loadPairedPeers(): void {
    this.computer.listPeers().subscribe({
      next: res => {
        const seen = new Set<string>();
        const options: ComputerPeerOption[] = [];
        for (const entry of res?.peers || []) {
          const name = (entry.name || entry.peer || '').trim();
          if (!name || seen.has(name) || entry.selfPeer || entry.inboundOnly || entry.invalidReason) {
            continue;
          }
          seen.add(name);
          options.push({
            name,
            hostname: entry.remoteHostname?.trim() || undefined,
            address: (entry.address || entry.remoteAddress || '').trim() || undefined,
            platform: entry.remotePlatform?.trim() || undefined
          });
        }
        this.pairedPeers = options;
      },
      error: () => {
        // Optional peer list — Local host + Custom peer remain available.
      }
    });
  }

  refreshPermission(): void {
    const sid = this.sessionId?.trim();
    if (!sid) {
      this.permissionLevel = 'ask';
      return;
    }
    this.computer.getPermission(sid, this.workspace).subscribe({
      next: res => {
        if (res?.ok && (res.level === 'ask' || res.level === 'allow' || res.level === 'deny')) {
          this.permissionLevel = res.level;
          this.permissionChanged.emit(res.level);
        }
      },
      error: () => {
        // Keep current permission display on background read failure.
      }
    });
  }

  onPermissionChange(next: ComputerPermissionLevel): void {
    const sid = this.sessionId?.trim();
    if (!sid || this.permissionSaving) return;
    const prev = this.permissionLevel;
    this.permissionLevel = next;
    this.permissionSaving = true;
    this.errorMessage = '';
    this.computer.setPermission(sid, next, this.workspace).subscribe({
      next: res => {
        this.permissionSaving = false;
        const resolved: ComputerPermissionLevel =
          res?.level === 'ask' || res?.level === 'allow' || res?.level === 'deny' ? res.level : next;
        this.permissionLevel = resolved;
        this.permissionChanged.emit(resolved);
        this.lastActionMessage = `Agent computer permission set to ${resolved.toUpperCase()} (applies on next turn)`;
      },
      error: err => {
        this.permissionSaving = false;
        this.permissionLevel = prev;
        this.errorMessage = err?.error?.message || err?.message || 'Failed to save computer permission';
      }
    });
  }

  get statusLabel(): string {
    if (!this.status) return 'Checking…';
    if (!this.status.available) return `${this.status.backend || 'unavailable'}`;
    const target = this.status.target && this.status.target !== 'local' ? `${this.status.target} · ` : '';
    const dims = this.status.screenWidth && this.status.screenHeight
      ? ` ${this.status.screenWidth}×${this.status.screenHeight}`
      : '';
    return `${target}${this.status.backend || 'ready'}${dims}`;
  }

  get activeReplayEvent(): ReplayEvent | null {
    return this.replayEvents.length > 0 && this.replayIndex >= 0 && this.replayIndex < this.replayEvents.length
      ? this.replayEvents[this.replayIndex]
      : null;
  }

  get activeReplayFrameUrl(): string {
    const ev = this.activeReplayEvent;
    if (!ev?.frameFile || !this.selectedReplayId) return '';
    return this.computer.replayFrameUrl(this.selectedReplayId, ev.frameFile);
  }

  get activeReplayCrosshair(): { xPct: number; yPct: number; label: string } | null {
    const ev = this.activeReplayEvent;
    if (!ev || ev.x == null || ev.y == null) return null;
    const mode = (ev.coordMode || '').toLowerCase();
    let xPct: number | undefined;
    let yPct: number | undefined;
    if (mode.includes('1000') || mode === 'normalized') {
      xPct = Math.max(0, Math.min(100, ev.x / 10));
      yPct = Math.max(0, Math.min(100, ev.y / 10));
    } else if (ev.width && ev.height && ev.width > 0 && ev.height > 0) {
      xPct = Math.max(0, Math.min(100, (ev.x / ev.width) * 100));
      yPct = Math.max(0, Math.min(100, (ev.y / ev.height) * 100));
    }
    return xPct !== undefined && yPct !== undefined
      ? { xPct, yPct, label: `(${Math.round(ev.x)}, ${Math.round(ev.y)})` }
      : null;
  }

  switchMode(next: 'live' | 'replay'): void {
    if (this.mode === next) return;
    this.mode = next;
    this.errorMessage = '';
    if (next === 'replay') {
      this.stopLiveStream();
      this.refreshReplays();
    } else {
      this.stopReplayPlayback();
    }
  }

  refreshStatus(): void {
    this.errorMessage = '';
    this.computer.status(this.peerName).subscribe({
      next: res => {
        this.status = res;
        this.statusChanged.emit(res);
        if (!res.ok && res.error) this.errorMessage = res.error;
      },
      error: err => {
        this.errorMessage = err?.error?.message || err?.message || 'Failed to query computer status';
      }
    });
  }

  refreshStatusAndScreenshot(): void {
    this.refreshStatus();
    if (this.liveStreamActive) {
      this.rebuildStreamUrl();
    } else {
      this.takeScreenshot();
    }
  }

  takeScreenshot(): void {
    if (this.busy) return;
    this.busy = true;
    this.errorMessage = '';
    this.computer.screenshot(this.peerName, this.activeRecordId || undefined).subscribe({
      next: res => {
        this.busy = false;
        this.status = res;
        this.statusChanged.emit(res);
        if (res.ok && res.image && res.image.dataUrl?.startsWith('data:image/')) {
          this.currentImage = res.image;
          this.lastActionMessage = res.output || 'Captured';
        } else {
          this.errorMessage = res.error || res.output || 'Screenshot unavailable';
        }
      },
      error: err => {
        this.busy = false;
        this.errorMessage = err?.error?.message || err?.message || 'Screenshot request failed';
      }
    });
  }

  onLiveStreamToggle(enabled: boolean): void {
    this.errorMessage = '';
    if (enabled) {
      this.rebuildStreamUrl();
    } else {
      this.stopLiveStream();
    }
  }

  onFpsChange(): void {
    if (this.liveStreamActive) this.rebuildStreamUrl();
  }

  onRecordToggle(enabled: boolean): void {
    if (enabled) {
      const prefix = this.peerName.trim() ? `peer-${this.peerName.trim()}` : 'web';
      this.activeRecordId = `${prefix}-${Date.now()}`.replace(/[^A-Za-z0-9._-]/g, '_');
    } else {
      this.activeRecordId = '';
    }
    if (this.liveStreamActive) this.rebuildStreamUrl();
  }

  onLiveImgError(): void {
    if (!this.liveStreamActive) return;
    this.errorMessage = 'Live MJPEG stream disconnected or backend unavailable.';
    this.stopLiveStream();
  }

  attachCurrentFrame(): void {
    if (this.liveStreamActive && this.liveImgRef?.nativeElement) {
      const captured = this.captureImgElementToAttachment(this.liveImgRef.nativeElement, 'live-frame');
      if (captured) {
        this.attachScreenshot.emit(captured);
        return;
      }
    }
    this.attachCurrentScreenshot();
  }

  attachCurrentScreenshot(): void {
    if (!this.currentImage?.dataUrl?.startsWith('data:image/')) return;
    const commaIdx = this.currentImage.dataUrl.indexOf(',');
    if (commaIdx < 0) return;
    const base64Data = this.currentImage.dataUrl.slice(commaIdx + 1);
    const mimeType = this.currentImage.mimeType || 'image/jpeg';
    const ext = mimeType.includes('png') ? 'png' : 'jpg';
    const targetPrefix = this.peerName.trim() ? `peer-${this.peerName.trim()}` : 'screen';
    const size = Math.floor((base64Data.length * 3) / 4);
    this.attachScreenshot.emit({
      filename: `${targetPrefix}-${Date.now()}.${ext}`,
      mimeType,
      base64Data,
      previewUrl: this.currentImage.dataUrl,
      size
    });
  }

  onScreenClick(event: MouseEvent, action: 'click' | 'double_click'): void {
    if (!this.interactiveMode || this.busy || (!this.currentImage && !this.liveStreamActive)) return;
    const coords = this.computeNormalizedCoords(event);
    if (!coords) return;
    this.dispatchAction({
      action,
      x: coords.normX,
      y: coords.normY,
      coordMode: 'normalized-1000',
      peer: this.peerName.trim() || undefined,
      record: this.activeRecordId || undefined,
      confirm: true,
      withScreenshot: !this.liveStreamActive
    }, coords);
  }

  onScreenContextMenu(event: MouseEvent): void {
    if (!this.interactiveMode || this.busy || (!this.currentImage && !this.liveStreamActive)) return;
    event.preventDefault();
    const coords = this.computeNormalizedCoords(event);
    if (!coords) return;
    this.dispatchAction({
      action: 'right_click',
      x: coords.normX,
      y: coords.normY,
      coordMode: 'normalized-1000',
      peer: this.peerName.trim() || undefined,
      record: this.activeRecordId || undefined,
      confirm: true,
      withScreenshot: !this.liveStreamActive
    }, coords);
  }

  sendTypeText(): void {
    if (!this.interactiveMode || this.busy || !this.typeText) return;
    const text = this.typeText;
    this.typeText = '';
    this.dispatchAction({
      action: 'type',
      text,
      peer: this.peerName.trim() || undefined,
      record: this.activeRecordId || undefined,
      confirm: true,
      withScreenshot: !this.liveStreamActive
    });
  }

  sendKey(key: string): void {
    if (!this.interactiveMode || this.busy) return;
    this.dispatchAction({
      action: 'key',
      key,
      peer: this.peerName.trim() || undefined,
      record: this.activeRecordId || undefined,
      confirm: true,
      withScreenshot: !this.liveStreamActive
    });
  }

  sendScroll(deltaY: number): void {
    if (!this.interactiveMode || this.busy) return;
    this.dispatchAction({
      action: 'scroll',
      x: 500,
      y: 500,
      deltaY,
      coordMode: 'normalized-1000',
      peer: this.peerName.trim() || undefined,
      record: this.activeRecordId || undefined,
      confirm: true,
      withScreenshot: !this.liveStreamActive
    });
  }

  // ── Replay Controls ───────────────────────────────────────────────────────

  refreshReplays(): void {
    this.replayLoading = true;
    this.errorMessage = '';
    this.computer.listReplays(this.replaySurfaceFilter).subscribe({
      next: res => {
        this.replayLoading = false;
        this.replays = res.recordings || [];
        if (this.replays.length > 0 && !this.replays.some(r => r.recordingId === this.selectedReplayId)) {
          this.selectedReplayId = this.replays[0].recordingId;
          this.loadReplay(this.selectedReplayId);
        } else if (this.replays.length === 0) {
          this.selectedReplayId = '';
          this.replayEvents = [];
        }
      },
      error: err => {
        this.replayLoading = false;
        this.errorMessage = err?.error?.message || err?.message || 'Failed to load replays';
      }
    });
  }

  exportSelectedReplay(format: 'jsonl' | 'grounding' = 'jsonl'): void {
    if (!this.selectedReplayId) return;
    const id = this.selectedReplayId;
    this.computer.exportReplay(id, format).subscribe({
      next: res => {
        if (!res.ok || res.content == null) {
          this.errorMessage = res.error || 'Failed to export replay';
          return;
        }
        const blob = new Blob([res.content], { type: 'application/x-ndjson;charset=utf-8' });
        const url = URL.createObjectURL(blob);
        const a = document.createElement('a');
        a.href = url;
        a.download = `${id}-${format}.jsonl`;
        a.click();
        URL.revokeObjectURL(url);
        this.lastActionMessage = `Exported ${res.exportedCount ?? 0} ${format} record(s)`;
      },
      error: err => {
        this.errorMessage = err?.error?.message || err?.message || 'Failed to export replay';
      }
    });
  }

  loadReplay(recordingId: string): void {
    this.stopReplayPlayback();
    this.selectedReplayId = recordingId;
    if (!recordingId) {
      this.replayEvents = [];
      this.replayIndex = 0;
      return;
    }
    this.replayLoading = true;
    this.computer.getReplay(recordingId).subscribe({
      next: res => {
        this.replayLoading = false;
        this.replayEvents = res.events || [];
        this.replayIndex = 0;
      },
      error: err => {
        this.replayLoading = false;
        this.errorMessage = err?.error?.message || err?.message || 'Failed to load replay timeline';
      }
    });
  }

  deleteSelectedReplay(): void {
    if (!this.selectedReplayId) return;
    const id = this.selectedReplayId;
    this.stopReplayPlayback();
    this.computer.deleteReplay(id).subscribe({
      next: () => {
        this.selectedReplayId = '';
        this.replayEvents = [];
        this.refreshReplays();
      },
      error: err => {
        this.errorMessage = err?.error?.message || err?.message || 'Failed to delete replay';
      }
    });
  }

  stepReplay(delta: number): void {
    if (this.replayEvents.length === 0) return;
    this.replayIndex = Math.max(0, Math.min(this.replayEvents.length - 1, this.replayIndex + delta));
  }

  onScrub(idx: number): void {
    this.replayIndex = Number(idx) || 0;
  }

  toggleReplayPlayback(): void {
    if (this.replayPlaying) {
      this.stopReplayPlayback();
      return;
    }
    if (this.replayEvents.length <= 1) return;
    if (this.replayIndex >= this.replayEvents.length - 1) this.replayIndex = 0;
    this.replayPlaying = true;
    const intervalMs = Math.max(150, Math.round(800 / (this.replaySpeed || 1)));
    this.playbackTimer = setInterval(() => {
      if (this.replayIndex >= this.replayEvents.length - 1) {
        this.stopReplayPlayback();
      } else {
        this.replayIndex++;
      }
    }, intervalMs);
  }

  restartPlaybackIfRunning(): void {
    if (!this.replayPlaying) return;
    this.stopReplayPlayback();
    this.toggleReplayPlayback();
  }

  attachCurrentReplayFrame(): void {
    if (!this.replayImgRef?.nativeElement || !this.activeReplayEvent) return;
    const captured = this.captureImgElementToAttachment(
      this.replayImgRef.nativeElement,
      `replay-${this.selectedReplayId}-step${this.activeReplayEvent.seq}`
    );
    if (captured) {
      this.attachScreenshot.emit(captured);
    }
  }

  private captureImgElementToAttachment(img: HTMLImageElement, prefix: string): CapturedScreenshotAttachment | null {
    const w = img.naturalWidth || img.width;
    const h = img.naturalHeight || img.height;
    if (w <= 0 || h <= 0) return null;
    try {
      const canvas = document.createElement('canvas');
      canvas.width = w;
      canvas.height = h;
      const ctx = canvas.getContext('2d');
      if (!ctx) return null;
      ctx.drawImage(img, 0, 0, w, h);
      const dataUrl = canvas.toDataURL('image/jpeg', 0.85);
      const comma = dataUrl.indexOf(',');
      if (comma < 0) return null;
      const base64Data = dataUrl.slice(comma + 1);
      return {
        filename: `${prefix}-${Date.now()}.jpg`,
        mimeType: 'image/jpeg',
        base64Data,
        previewUrl: dataUrl,
        size: Math.floor((base64Data.length * 3) / 4)
      };
    } catch {
      return null;
    }
  }

  private dispatchAction(
    req: RemoteComputerActionRequest,
    clickMarker?: { xPct: number; yPct: number; label: string }
  ): void {
    this.busy = true;
    this.errorMessage = '';
    if (clickMarker) this.lastClick = clickMarker;
    this.computer.action(req).subscribe({
      next: res => {
        this.busy = false;
        if (res.ok) {
          this.lastActionMessage = res.output || `${req.action} sent`;
          if (res.image && res.image.dataUrl?.startsWith('data:image/')) {
            this.currentImage = res.image;
          }
        } else {
          this.errorMessage = res.error || res.output || `Action ${req.action} failed`;
        }
      },
      error: err => {
        this.busy = false;
        this.errorMessage = err?.error?.message || err?.message || `Action ${req.action} failed`;
      }
    });
  }

  private rebuildStreamUrl(): void {
    this.activeStreamUrl = this.computer.streamUrl({
      fps: this.streamFps,
      peer: this.peerName.trim() || undefined,
      record: this.activeRecordId || undefined,
      nonce: Date.now()
    });
  }

  private stopLiveStream(): void {
    this.liveStreamActive = false;
    this.activeStreamUrl = '';
  }

  private stopReplayPlayback(): void {
    this.replayPlaying = false;
    if (this.playbackTimer) {
      clearInterval(this.playbackTimer);
      this.playbackTimer = null;
    }
  }

  private computeNormalizedCoords(
    event: MouseEvent
  ): { normX: number; normY: number; xPct: number; yPct: number; label: string } | null {
    const el = (event.currentTarget as HTMLElement)?.querySelector('img') as HTMLImageElement | null;
    if (!el) return null;
    const rect = el.getBoundingClientRect();
    if (rect.width <= 0 || rect.height <= 0) return null;
    const relX = Math.max(0, Math.min(1, (event.clientX - rect.left) / rect.width));
    const relY = Math.max(0, Math.min(1, (event.clientY - rect.top) / rect.height));
    const normX = Math.round(relX * 1000);
    const normY = Math.round(relY * 1000);
    return {
      normX,
      normY,
      xPct: relX * 100,
      yPct: relY * 100,
      label: `(${normX}, ${normY})`
    };
  }
}
