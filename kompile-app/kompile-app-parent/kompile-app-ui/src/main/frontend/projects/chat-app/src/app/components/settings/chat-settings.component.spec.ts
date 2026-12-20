/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

import { HttpClientTestingModule, HttpTestingController } from '@angular/common/http/testing';
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { NoopAnimationsModule } from '@angular/platform-browser/animations';

import { ChatSettingsComponent } from './chat-settings.component';
import { RealTimeAudioStreamService } from '../../services/real-time-audio-stream.service';

describe('ChatSettingsComponent', () => {
  let fixture: ComponentFixture<ChatSettingsComponent>;
  let component: ChatSettingsComponent;
  let http: HttpTestingController;
  let voiceService: RealTimeAudioStreamService;
  let originalFetch: typeof window.fetch;

  beforeEach(async () => {
    originalFetch = window.fetch;
    await TestBed.configureTestingModule({
      imports: [ChatSettingsComponent, HttpClientTestingModule, NoopAnimationsModule]
    }).compileComponents();

    voiceService = TestBed.inject(RealTimeAudioStreamService);
    voiceService.resetSettings();

    fixture = TestBed.createComponent(ChatSettingsComponent);
    component = fixture.componentInstance;
    http = TestBed.inject(HttpTestingController);
    fixture.detectChanges();
  });

  afterEach(() => {
    voiceService.resetSettings();
    window.fetch = originalFetch;
    http.verify();
  });

  it('loads the managed Model Staging dependency', () => {
    const request = http.expectOne('/api/service-endpoints');
    expect(request.request.method).toBe('GET');
    request.flush({ stagingUrl: 'http://staging.example:18090' });

    expect(component.stagingUrl).toBe('http://staging.example:18090');
  });

  it('saves only the Chat dependency endpoint', () => {
    http.expectOne('/api/service-endpoints').flush({ stagingUrl: 'http://localhost:8090' });
    component.stagingUrl = 'http://staging.example:18090/';

    component.save();

    const request = http.expectOne('/api/service-endpoints');
    expect(request.request.method).toBe('POST');
    expect(request.request.body).toEqual({ stagingUrl: 'http://staging.example:18090' });
    request.flush({ stagingUrl: 'http://staging.example:18090' });
  });

  it('rejects an invalid dependency URL without making a request', () => {
    http.expectOne('/api/service-endpoints').flush({ stagingUrl: 'http://localhost:8090' });
    component.stagingUrl = 'not-a-url';

    component.save();

    expect(component.error).toContain('HTTP(S)');
    http.expectNone(request => request.method === 'POST');
  });

  it('keeps voice playback optional by default and shows local-runtime requirement plus Piper/Kokoro model picker when enabled', () => {
    http.expectOne('/api/service-endpoints').flush({ stagingUrl: 'http://localhost:8090' });
    window.fetch = jasmine.createSpy('fetch').and.resolveTo(
      new Response(JSON.stringify({
        configured: true,
        localRuntimeInstalled: false,
        stagingReachable: false,
        ready: false,
        installCommand: 'kompile install local-runtime',
      }), { status: 200, headers: { 'Content-Type': 'application/json' } })
    ) as unknown as typeof window.fetch;

    expect(component.voiceEnabled).toBeFalse();
    expect(fixture.nativeElement.querySelector('[data-testid="settings-voice-config"]')).toBeNull();

    component.onVoiceToggle(true);
    fixture.detectChanges();

    const notice: HTMLElement | null = fixture.nativeElement.querySelector('[data-testid="settings-voice-local-runtime-notice"]');
    expect(notice).not.toBeNull();
    expect(notice?.textContent).toContain('local-runtime');
    expect(fixture.nativeElement.querySelector('[data-testid="settings-voice-install-local-runtime-btn"]')).not.toBeNull();

    component.onVoiceEngineChange('piper');
    fixture.detectChanges();
    expect(component.voiceSettings.model).toBe('piper-en-us-lessac-medium');

    component.onVoiceModelChange('custom-piper-model');
    expect(component.voiceSettings.model).toBe('custom-piper-model');
  });
});
