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
import { CalendarPageComponent } from './calendar-page.component';
import { KourierService } from '../../services/kourier.service';

describe('CalendarPageComponent (Kourier)', () => {
  let fixture: ComponentFixture<CalendarPageComponent>;
  let http: HttpTestingController;

  beforeEach(async () => {
    const interopSpy = jasmine.createSpyObj<AppInteropService>('AppInteropService', ['openApp']);
    interopSpy.openApp.and.returnValue(of({
      ok: true,
      started: false,
      appId: 'chat-harness',
      url: 'https://fedora.tail883e56.ts.net:8081',
      deepLinks: { chat: 'https://fedora.tail883e56.ts.net:8081/#/chat' }
    }));

    await TestBed.configureTestingModule({
      imports: [CalendarPageComponent, HttpClientTestingModule, NoopAnimationsModule],
      providers: [
        KourierService,
        { provide: AppInteropService, useValue: interopSpy }
      ]
    }).compileComponents();

    const svc = TestBed.inject(KourierService);
    spyOn(svc, 'connectLiveStream').and.stub();

    http = TestBed.inject(HttpTestingController);
    fixture = TestBed.createComponent(CalendarPageComponent);
    fixture.detectChanges();
  });

  afterEach(() => {
    http.verify();
  });

  function flushInitialLoad(): void {
    const now = Date.now();
    http.match(r => r.url === '/api/kourier/peers').forEach(req => req.flush([
      { peer: 'local', local: true, reachable: true, inboundOnly: false, address: '', hostname: 'workstation', lastSyncMs: now, activeCount: 1, blockedCount: 0, concludedCount: 1, unreadInboxCount: 0, scheduleCount: 1 }
    ]));
    http.match(r => r.url === '/api/kourier/models').forEach(req => req.flush({
      defaultProvider: 'gemini',
      defaultModel: 'gemini-4-neon-high',
      defaultAgent: 'coder',
      models: [{ id: 'gemini-4-neon-high', label: 'gemini-4-neon-high (gemini · default)', provider: 'gemini', peer: 'local', source: 'host-default', serving: true }],
      providers: ['gemini', 'anthropic', 'openai'],
      agents: ['coder', 'researcher']
    }));
    http.match(r => r.url === '/api/kourier/calendar').forEach(req => req.flush([
      {
        entryId: 'cal:sched:session-loop:s1:lp1:' + now,
        kind: 'RECURRING_TASK',
        peer: 'local',
        title: 'Check mobile builds',
        summary: 'this is a system wakeup to check for the mobile builds',
        startMs: now,
        projected: true,
        status: 'ACTIVE',
        scheduleId: 'session-loop:s1:lp1',
        sessionId: 's1',
        source: 'kompile',
        workingDirectory: '/repo/kompile',
        projectName: 'kompile'
      }
    ]));
    http.match(r => r.url === '/api/kourier/schedules').forEach(req => req.flush([
      {
        id: 'session-loop:s1:lp1',
        title: 'Check mobile builds',
        kind: 'RECURRING_TASK',
        scheduleType: 'INTERVAL',
        schedule: '30m',
        targetPeer: 'local',
        targetSessionId: 's1',
        workingDirectory: '/repo/kompile',
        prompt: 'this is a system wakeup to check for the mobile builds',
        actionMode: 'RUN_PROMPT',
        status: 'ACTIVE',
        sourceStore: 'session-loop',
        fireCount: 12
      }
    ]));
    http.match(r => r.url === '/api/kourier/chats').forEach(req => req.flush([
      {
        peer: 'local',
        sessionId: 's1',
        source: 'kompile',
        sourceDisplayName: 'Kompile transcripts',
        title: 'Mobile Build Session',
        workingDirectory: '/repo/kompile',
        projectName: 'kompile',
        status: 'ACTIVE',
        timestampMs: now
      }
    ]));
    fixture.detectChanges();
  }

  it('switches across Day, Week, Month, and Year views and inspects pre-existing chat loops', () => {
    flushInitialLoad();

    expect(fixture.nativeElement.querySelector('[data-testid="cal-view-month"]')).toBeTruthy();
    const sidebarItems = fixture.nativeElement.querySelectorAll('[data-testid="sidebar-schedule-item"]');
    expect(sidebarItems.length).toBe(1);

    // Click sidebar pre-existing loop to inspect & verify interactive controls
    (sidebarItems[0] as HTMLButtonElement).click();
    fixture.detectChanges();
    const inspector = fixture.nativeElement.querySelector('[data-testid="calendar-event-inspector"]');
    expect(inspector).toBeTruthy();
    expect(inspector.textContent).toContain('Mobile Build Session');
    expect(fixture.nativeElement.querySelector('[data-testid="calendar-pause-btn"]')).toBeTruthy();

    // Switch through Week, Day, and Year granularities
    (fixture.nativeElement.querySelector('[data-testid="cal-granularity-week"]') as HTMLButtonElement).click();
    flushInitialLoad();
    expect(fixture.nativeElement.querySelector('[data-testid="cal-view-week"]')).toBeTruthy();

    (fixture.nativeElement.querySelector('[data-testid="cal-granularity-day"]') as HTMLButtonElement).click();
    flushInitialLoad();
    expect(fixture.nativeElement.querySelector('[data-testid="cal-view-day"]')).toBeTruthy();

    (fixture.nativeElement.querySelector('[data-testid="cal-granularity-year"]') as HTMLButtonElement).click();
    flushInitialLoad();
    expect(fixture.nativeElement.querySelector('[data-testid="cal-view-year"]')).toBeTruthy();

    // Open Create form and verify Chat Picker is present (no manual UUID input)
    (fixture.nativeElement.querySelector('[data-testid="cal-create-btn"]') as HTMLButtonElement).click();
    fixture.detectChanges();
    expect(fixture.nativeElement.querySelector('[data-testid="chat-session-picker"]')).toBeTruthy();
  });
});
