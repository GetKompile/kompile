/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

import { CommonModule } from '@angular/common';
import { HttpClient } from '@angular/common/http';
import { Component, OnInit, Optional } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { MatButtonModule } from '@angular/material/button';
import { MatCardModule } from '@angular/material/card';
import { MatDialog, MatDialogModule } from '@angular/material/dialog';
import { MatFormFieldModule } from '@angular/material/form-field';
import { MatIconModule } from '@angular/material/icon';
import { MatInputModule } from '@angular/material/input';
import { MatProgressSpinnerModule } from '@angular/material/progress-spinner';
import { MatSnackBar, MatSnackBarModule } from '@angular/material/snack-bar';
import { Router } from '@angular/router';
import { finalize } from 'rxjs/operators';
import { isHarnessBackendMode } from '@shared/services/config.service';
import { ModelStatusIndicatorComponent } from '@shared/components/model-status-indicator/model-status-indicator.component';
import { CliAuthDialogComponent } from '../cli-auth-dialog/cli-auth-dialog.component';
import {
  DEFAULT_VOICE_PLAYBACK_SETTINGS,
  RealTimeAudioStreamService,
  VoiceExecutionMode,
  VoiceModelOption,
  VoicePeerOption,
  VoicePlaybackEngine,
  VoicePlaybackSettings,
  VoicePlaybackStatus,
} from '../../services/real-time-audio-stream.service';

interface ServiceEndpointsConfig {
  stagingUrl: string;
}

/**
 * Chat-owned connection settings.
 *
 * The end-user Chat package persists its Model Staging dependency through the
 * managed service-endpoints.json surface shared with the CLI. It deliberately
 * does not use Spring properties, environment-specific Angular builds, or
 * browser-local storage.
 */
@Component({
  selector: 'app-chat-settings',
  standalone: true,
  imports: [
    CommonModule,
    FormsModule,
    MatButtonModule,
    MatCardModule,
    MatDialogModule,
    MatFormFieldModule,
    MatIconModule,
    MatInputModule,
    MatProgressSpinnerModule,
    MatSnackBarModule,
    ModelStatusIndicatorComponent
  ],
  templateUrl: './chat-settings.component.html',
  styleUrls: ['./chat-settings.component.css']
})
export class ChatSettingsComponent implements OnInit {
  stagingUrl = 'http://localhost:8090';
  harnessMode = false;
  showModelStatus = false;
  loading = false;
  saving = false;
  error = '';

  constructor(
    private readonly http: HttpClient,
    private readonly snackBar: MatSnackBar,
    private readonly router: Router,
    @Optional() private readonly dialog?: MatDialog,
    @Optional() private readonly voiceService?: RealTimeAudioStreamService
  ) {}

  ngOnInit(): void {
    this.harnessMode = isHarnessBackendMode();
    if (this.voiceService?.enabled && !this.voiceService.status) {
      void this.voiceService.refreshStatus();
    }
    if (this.harnessMode) return;
    this.loading = true;
    this.error = '';
    this.http.get<ServiceEndpointsConfig>('/api/service-endpoints')
      .pipe(finalize(() => this.loading = false))
      .subscribe({
        next: config => this.stagingUrl = config.stagingUrl,
        error: error => this.error = error?.error?.error || 'Could not load service connections.'
      });
  }

  save(): void {
    const normalized = this.normalizeHttpBaseUrl(this.stagingUrl);
    if (!normalized) {
      this.error = 'Enter an HTTP(S) Model Staging base URL.';
      return;
    }

    this.saving = true;
    this.error = '';
    this.http.post<ServiceEndpointsConfig>('/api/service-endpoints', { stagingUrl: normalized })
      .pipe(finalize(() => this.saving = false))
      .subscribe({
        next: config => {
          this.stagingUrl = config.stagingUrl;
          this.snackBar.open('Model Staging connection saved', 'Close', { duration: 3000 });
        },
        error: error => this.error = error?.error?.error || 'Could not save service connections.'
      });
  }

  /**
   * CLI session state (model/role/fast/reminders/loops/queue) lives with the
   * chat view's harness connection, not here. Navigate back and ask the chat to
   * open its Session Configuration dialog on arrival.
   */
  openCliChatConfiguration(): void {
    this.router.navigate(['/chat'], { queryParams: { openCliConfig: '1' } });
  }

  openProviderAuth(): void {
    this.dialog?.open(CliAuthDialogComponent, { width: '760px', maxWidth: '95vw' });
  }

  openSourcesAndPeers(): void {
    this.router.navigate(['/sources']);
  }

  openProcessesManager(): void {
    this.router.navigate(['/processes']);
  }

  get voiceSettings(): VoicePlaybackSettings {
    return this.voiceService?.settings ?? { ...DEFAULT_VOICE_PLAYBACK_SETTINGS };
  }

  get voiceEnabled(): boolean {
    return Boolean(this.voiceService?.enabled);
  }

  get voiceStatus(): VoicePlaybackStatus | null {
    return this.voiceService?.status ?? null;
  }

  get voiceStatusLoading(): boolean {
    return Boolean(this.voiceService?.statusLoading$.value);
  }

  get voiceModelsForEngine(): VoiceModelOption[] {
    if (!this.voiceService) return [];
    return this.voiceService.getModelsForEngine(this.voiceService.settings.engine);
  }

  get kokoroVoices(): string[] {
    return this.voiceService?.getKokoroVoices() ?? [];
  }

  get voicePeers(): VoicePeerOption[] {
    return this.voiceService?.status?.peers ?? [];
  }

  get voiceReadyForSelectedMode(): boolean {
    const status = this.voiceStatus;
    if (!status) return false;
    const mode = this.voiceSettings.executionMode;
    if (mode === 'peer') return status.peerAvailable;
    if (mode === 'local') return status.localRuntimeInstalled;
    if (mode === 'staging') return status.stagingReachable;
    return status.ready;
  }

  get voiceTesting(): boolean {
    return Boolean(this.voiceService?.isSpeaking('settings-voice-test'));
  }

  onVoiceToggle(enabled: boolean): void {
    this.voiceService?.setEnabled(enabled);
  }

  onVoiceExecutionModeChange(executionMode: VoiceExecutionMode): void {
    if (!this.voiceService) return;
    const patch: Partial<VoicePlaybackSettings> = { executionMode };
    if (executionMode === 'peer' && !this.voiceService.settings.peer) {
      const firstPeer = this.voicePeers[0]?.name || '';
      if (firstPeer) {
        patch.peer = firstPeer;
      }
    }
    this.voiceService.updateSettings(patch);
  }

  onVoicePeerChange(peer: string): void {
    this.voiceService?.updateSettings({ peer });
  }

  openPeersPage(): void {
    this.router.navigate(['/sources'], { queryParams: { tab: 'peers' } });
  }

  onVoiceEngineChange(engine: VoicePlaybackEngine): void {
    this.voiceService?.setEngine(engine);
  }

  onVoiceModelChange(model: string): void {
    this.voiceService?.updateSettings({ model });
  }

  onVoiceNameChange(voice: string): void {
    this.voiceService?.updateSettings({ voice });
  }

  onVoiceSpeedChange(speed: number): void {
    const numeric = Number(speed);
    if (Number.isFinite(numeric)) {
      this.voiceService?.updateSettings({ speed: numeric });
    }
  }

  onVoiceAutoPlayChange(autoPlay: boolean): void {
    this.voiceService?.updateSettings({ autoPlay });
  }

  refreshVoiceStatus(): void {
    void this.voiceService?.refreshStatus();
  }

  openLocalRuntimeDownload(): void {
    this.router.navigate(['/sources'], { queryParams: { tab: 'sources', kind: 'local-runtime' } });
  }

  openLocalModels(): void {
    this.router.navigate(['/sources'], { queryParams: { tab: 'local-models' } });
  }

  testVoicePlayback(): void {
    const svc = this.voiceService;
    if (!svc || !svc.enabled) return;
    if (svc.isSpeaking('settings-voice-test')) {
      svc.stop();
      return;
    }
    void svc.speak('settings-voice-test', 'Kompile local voice playback is ready.').then(() => {
      if (svc.error$.value) {
        this.snackBar.open(svc.error$.value, 'Close', { duration: 5000 });
      }
    });
  }

  private normalizeHttpBaseUrl(value: string): string | null {
    try {
      const url = new URL((value || '').trim());
      if ((url.protocol !== 'http:' && url.protocol !== 'https:') ||
          url.username || url.password || url.search || url.hash) {
        return null;
      }
      return url.toString().replace(/\/$/, '');
    } catch {
      return null;
    }
  }
}
