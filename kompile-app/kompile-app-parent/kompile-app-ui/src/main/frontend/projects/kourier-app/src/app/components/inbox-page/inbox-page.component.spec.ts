/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */

import { ComponentFixture, TestBed } from '@angular/core/testing';
import { HttpClientTestingModule, HttpTestingController } from '@angular/common/http/testing';
import { NoopAnimationsModule } from '@angular/platform-browser/animations';
import { of } from 'rxjs';
import { AppInteropService } from '@shared/services/app-interop.service';
import { InboxPageComponent } from './inbox-page.component';
import { KourierService } from '../../services/kourier.service';

describe('InboxPageComponent (Kourier)', () => {
  let fixture: ComponentFixture<InboxPageComponent>;
  let http: HttpTestingController;
  let interopSpy: jasmine.SpyObj<AppInteropService>;

  beforeEach(async () => {
    interopSpy = jasmine.createSpyObj<AppInteropService>('AppInteropService', ['openApp']);
    interopSpy.openApp.and.returnValue(of({
      ok: true,
      started: false,
      appId: 'chat-harness',
      url: 'http://localhost:8081',
      deepLinks: { chat: 'http://localhost:8081/#/chat' }
    }));

    await TestBed.configureTestingModule({
      imports: [InboxPageComponent, HttpClientTestingModule, NoopAnimationsModule],
      providers: [
        KourierService,
        { provide: AppInteropService, useValue: interopSpy }
      ]
    }).compileComponents();

    const svc = TestBed.inject(KourierService);
    spyOn(svc, 'connectLiveStream').and.stub();

    http = TestBed.inject(HttpTestingController);
    fixture = TestBed.createComponent(InboxPageComponent);
    fixture.detectChanges();
  });

  afterEach(() => {
    http.verify();
  });

  it('renders blocked and concluded agent cards and deep-links into Web Harness on click', () => {
    const now = Date.now();
    http.expectOne(r => r.url === '/api/kourier/overview').flush({
      generatedAtMs: now,
      peers: [
        { peer: 'local', local: true, reachable: true, inboundOnly: false, address: '', hostname: 'workstation', lastSyncMs: now, activeCount: 0, blockedCount: 0, concludedCount: 1, unreadInboxCount: 1, scheduleCount: 1 },
        { peer: 'dgx-spark', local: false, reachable: true, inboundOnly: false, address: 'tls://10.0.0.5:7337', hostname: 'dgx-spark', lastSyncMs: now, activeCount: 0, blockedCount: 1, concludedCount: 0, unreadInboxCount: 1, scheduleCount: 0 }
      ],
      blockedAgents: [
        {
          eventId: 'evt:dgx-spark:claude-code:r-99',
          peer: 'dgx-spark',
          sessionId: 'r-99',
          source: 'claude-code',
          sourceDisplayName: 'Claude Code',
          workingDirectory: '/workspace/dl4j',
          projectName: 'dl4j',
          title: 'GPU Kernel Verification',
          status: 'BLOCKED',
          blockedKind: 'APPROVAL',
          blockedReason: 'Waiting for user approval',
          summary: 'Waiting for user approval',
          lastTurnIndex: 4,
          timestampMs: now - 60_000,
          blockedSinceMs: now - 60_000
        }
      ],
      concludedAgents: [
        {
          eventId: 'evt:local:kompile:l-1',
          peer: 'local',
          sessionId: 'l-1',
          source: 'kompile',
          sourceDisplayName: 'Kompile',
          workingDirectory: '/repo/kompile',
          projectName: 'kompile',
          title: 'Build Kourier',
          status: 'CONCLUDED',
          blockedKind: 'NONE',
          summary: 'All tests green.',
          lastTurnIndex: 2,
          timestampMs: now - 10_000,
          blockedSinceMs: 0
        }
      ],
      activeAgents: [
        {
          eventId: 'evt:local:agy:a-1',
          peer: 'local',
          sessionId: 'a-1',
          source: 'agy',
          sourceDisplayName: 'Antigravity',
          workingDirectory: '/repo/kompile',
          projectName: 'kompile',
          title: 'Live Refactor Session',
          status: 'ACTIVE',
          blockedKind: 'NONE',
          summary: 'Running mcp_kompile_edit: updating Kourier live tail',
          lastTurnIndex: 7,
          timestampMs: now - 1_000,
          blockedSinceMs: 0,
          activeReason: 'Updating in Antigravity',
          activeTool: 'mcp_kompile_edit',
          runningProcesses: 1
        }
      ],
      unreadInboxCount: 2,
      activeScheduleCount: 1
    });

    http.expectOne(r => r.url === '/api/kourier/inbox').flush([
      {
        id: 'evt:dgx-spark:claude-code:r-99',
        peer: 'dgx-spark',
        kind: 'BLOCKED_AGENT',
        priority: 'URGENT',
        title: 'GPU Kernel Verification',
        body: 'Waiting for user approval',
        timestampMs: now - 60_000,
        triageState: 'UNREAD',
        snoozeUntilMs: 0,
        sessionId: 'r-99',
        source: 'claude-code',
        workingDirectory: '/workspace/dl4j',
        projectName: 'dl4j',
        blockedKind: 'APPROVAL',
        blockedReason: 'Waiting for user approval',
        requiresAck: true,
        actionable: true
      }
    ]);

    fixture.detectChanges();

    const activeCards = fixture.nativeElement.querySelectorAll('[data-testid="active-agent-card"]');
    const blockedCards = fixture.nativeElement.querySelectorAll('[data-testid="blocked-agent-card"]');
    const concludedCards = fixture.nativeElement.querySelectorAll('[data-testid="concluded-agent-card"]');
    expect(activeCards.length).toBe(1);
    expect(blockedCards.length).toBe(1);
    expect(concludedCards.length).toBe(1);

    const svc = TestBed.inject(KourierService);
    spyOn(svc, 'streamSessionTail').and.returnValue(of({
      peer: 'local',
      source: 'agy',
      sourceDisplayName: 'Antigravity',
      sessionId: 'a-1',
      title: 'Live Refactor Session',
      workingDirectory: '/repo/kompile',
      active: true,
      activeReason: 'Updating in Antigravity',
      fingerprint: 'fp-1',
      lastModifiedMs: now,
      totalTurns: 7,
      turns: [{ role: 'assistant', content: 'Streaming live output...', inProgress: true }]
    }));
    const liveTailBtn = fixture.nativeElement.querySelector('[data-testid="live-tail-btn"]') as HTMLButtonElement;
    liveTailBtn.click();
    fixture.detectChanges();
    const tailPanel = fixture.nativeElement.querySelector('[data-testid="session-live-tail-panel"]');
    expect(tailPanel).toBeTruthy();
    expect(tailPanel.textContent).toContain('Streaming live output...');

    const unblockBtn = fixture.nativeElement.querySelector('[data-testid="unblock-in-chat-btn"]') as HTMLButtonElement;
    unblockBtn.click();

    expect(interopSpy.openApp).toHaveBeenCalledWith('chat-harness', jasmine.objectContaining({
      deepLink: 'chat',
      autoLaunch: true,
      queryParams: jasmine.objectContaining({
        peer: 'dgx-spark',
        source: 'claude-code',
        sessionId: 'r-99',
        workingDirectory: '/workspace/dl4j',
        autoConnect: '1'
      })
    }));
  });
});
