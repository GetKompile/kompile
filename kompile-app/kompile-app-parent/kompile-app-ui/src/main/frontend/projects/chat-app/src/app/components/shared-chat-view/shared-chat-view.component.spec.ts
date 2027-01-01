/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */

import { ComponentFixture, TestBed } from '@angular/core/testing';
import { HttpClientTestingModule, HttpTestingController } from '@angular/common/http/testing';
import { ActivatedRoute, convertToParamMap } from '@angular/router';
import { BehaviorSubject } from 'rxjs';
import { SharedChatViewComponent } from './shared-chat-view.component';

describe('SharedChatViewComponent', () => {
  let fixture: ComponentFixture<SharedChatViewComponent>;
  let http: HttpTestingController;
  let paramMap$: BehaviorSubject<ReturnType<typeof convertToParamMap>>;

  beforeEach(async () => {
    paramMap$ = new BehaviorSubject(convertToParamMap({ shareId: 'shr_test_123456' }));
    await TestBed.configureTestingModule({
      imports: [HttpClientTestingModule, SharedChatViewComponent],
      providers: [
        { provide: ActivatedRoute, useValue: { paramMap: paramMap$.asObservable() } }
      ]
    }).compileComponents();

    fixture = TestBed.createComponent(SharedChatViewComponent);
    http = TestBed.inject(HttpTestingController);
  });

  afterEach(() => {
    http.verify();
  });

  it('loads and renders a read-only shared chat snapshot without any composer controls', () => {
    fixture.detectChanges();
    const req = http.expectOne(r => r.method === 'GET' && r.url.endsWith('/agents/chat/workspace/shares/shr_test_123456'));
    req.flush({
      shareId: 'shr_test_123456',
      title: 'GPU Kernel Walkthrough',
      source: 'kompile',
      sourceDisplayName: 'Kompile',
      model: 'claude-sonnet-4-6',
      createdAt: '2027-01-01T00:00:00Z',
      turnCount: 2,
      turns: [
        { role: 'user', content: 'Explain warp occupancy' },
        {
          role: 'assistant',
          content: 'Warp occupancy measures active warps per SM.',
          thinking: 'Check register limits',
          toolUses: [{ name: 'Read', status: 'completed', ok: true }]
        }
      ]
    });
    fixture.detectChanges();

    const el: HTMLElement = fixture.nativeElement;
    expect(el.querySelector('[data-testid="shared-chat-title"]')?.textContent).toContain('GPU Kernel Walkthrough');
    expect(el.querySelector('[data-testid="shared-readonly-badge"]')?.textContent).toContain('Read-only shared chat');
    expect(el.querySelectorAll('.shared-turn').length).toBe(2);
    expect(el.querySelector('textarea')).toBeNull();
    expect(el.querySelector('input')).toBeNull();
  });

  it('shows a clear revoked/missing message when the share link returns 404', () => {
    fixture.detectChanges();
    const req = http.expectOne(r => r.url.endsWith('/agents/chat/workspace/shares/shr_test_123456'));
    req.flush({ message: 'Not found' }, { status: 404, statusText: 'Not Found' });
    fixture.detectChanges();

    const el: HTMLElement = fixture.nativeElement;
    expect(el.querySelector('[data-testid="shared-error"]')?.textContent).toContain('does not exist or has been revoked');
  });
});
