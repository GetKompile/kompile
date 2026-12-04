/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
import { HttpClientTestingModule, HttpTestingController } from '@angular/common/http/testing';
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { MAT_DIALOG_DATA, MatDialogRef } from '@angular/material/dialog';
import { NoopAnimationsModule } from '@angular/platform-browser/animations';
import { CliAuthDialogComponent } from './cli-auth-dialog.component';

describe('CliAuthDialogComponent', () => {
  let fixture: ComponentFixture<CliAuthDialogComponent>;
  let component: CliAuthDialogComponent;
  let http: HttpTestingController;

  const statusPayload = {
    ok: true,
    providers: [
      {
        id: 'openai',
        label: 'OpenAI',
        vendor: 'openai',
        category: 'llm',
        kind: 'oauth+api-key',
        oauthProvider: 'openai-codex',
        connected: true,
        activeAccount: 'work',
        statusText: '1 stored credential',
        loginMethods: ['browser'],
        supportsApiKey: true,
        interactiveLogin: true,
        credentials: [{ providerId: 'openai', name: 'work', type: 'api_key', active: true }]
      },
      {
        id: 'reddit',
        label: 'Reddit',
        vendor: 'reddit',
        category: 'integration',
        kind: 'oauth',
        oauthProvider: 'reddit',
        connected: false,
        statusText: 'Not signed in',
        loginMethods: ['browser'],
        supportsApiKey: false,
        interactiveLogin: true,
        clientRegistration: {
          configured: false,
          source: 'none',
          requiresClientId: true,
          requiresClientSecret: true,
          requiresTenantId: false,
          setupHint: 'Create a Reddit web app.',
          redirectUri: 'http://127.0.0.1:1456/oauth/callback'
        },
        credentials: []
      }
    ],
    erpSourceTypes: ['ODATA', 'SAP_NETWEAVER'],
    erpConnections: [
      {
        sourceType: 'ODATA',
        name: 'prod-odata',
        serviceRoot: 'https://erp.example.com/odata',
        authMode: 'basic',
        username: 'svc'
      }
    ],
    obsidianVaults: [
      {
        name: 'notes',
        vaultPath: '/tmp/vault',
        restApiUrl: 'https://127.0.0.1:27124',
        enabled: true,
        autoWatch: true,
        syncIntervalMinutes: 15,
        hasRestApiToken: true,
        vaultPathExists: true
      }
    ]
  };

  beforeEach(async () => {
    await TestBed.configureTestingModule({
      imports: [CliAuthDialogComponent, HttpClientTestingModule, NoopAnimationsModule],
      providers: [
        { provide: MatDialogRef, useValue: { close: jasmine.createSpy('close') } },
        { provide: MAT_DIALOG_DATA, useValue: {} }
      ]
    }).compileComponents();

    fixture = TestBed.createComponent(CliAuthDialogComponent);
    component = fixture.componentInstance;
    http = TestBed.inject(HttpTestingController);
    fixture.detectChanges();
    http.expectOne('/api/agents/chat/auth/status').flush(statusPayload);
    fixture.detectChanges();
  });

  afterEach(() => http.verify());

  it('splits LLM providers and external integrations into separate tabs and saves OAuth client registration', () => {
    expect(component.llmProviders.length).toBe(1);
    expect(component.integrationProviders.length).toBe(1);
    expect(component.selected?.id).toBe('openai');

    component.setTab('integration');
    fixture.detectChanges();
    expect(component.selected?.id).toBe('reddit');

    component.clientIdInput = 'reddit-cid';
    component.clientSecretInput = 'reddit-secret';
    component.saveClientRegistration();

    const saveReq = http.expectOne('/api/agents/chat/auth/client');
    expect(saveReq.request.method).toBe('POST');
    expect(saveReq.request.body).toEqual({
      provider: 'reddit',
      clientId: 'reddit-cid',
      clientSecret: 'reddit-secret',
      tenantId: null
    });
    saveReq.flush({ ok: true, message: 'Saved OAuth application registration for reddit.' });
    http.expectOne('/api/agents/chat/auth/status').flush(statusPayload);
    expect(component.changed).toBeTrue();
  });

  it('loads and updates Crawl Manager NoteSync config and runs connection actions on the Obsidian tab', () => {
    component.setTab('obsidian');
    fixture.detectChanges();

    const cfgReq = http.expectOne('/api/agents/chat/integrations/sync-config');
    expect(cfgReq.request.method).toBe('GET');
    cfgReq.flush({
      obsidianEnabled: true,
      obsidianFileWatchEnabled: true,
      notionEnabled: false,
      schedulerEnabled: true,
      schedulerCheckIntervalMs: 300000
    });
    expect(component.noteSyncReachable).toBeTrue();
    expect(component.noteSyncObsidianEnabled).toBeTrue();

    component.noteSyncNotionEnabled = true;
    component.saveNoteSyncConfig();
    const putReq = http.expectOne('/api/agents/chat/integrations/sync-config');
    expect(putReq.request.method).toBe('PUT');
    expect(putReq.request.body.notionEnabled).toBeTrue();
    putReq.flush({
      obsidianEnabled: true,
      obsidianFileWatchEnabled: true,
      notionEnabled: true,
      schedulerEnabled: true,
      schedulerCheckIntervalMs: 300000
    });

    component.noteSyncFactSheetId = 4;
    component.loadNoteSyncConnections();
    const listReq = http.expectOne('/api/agents/chat/integrations/sync-connections?factSheetId=4');
    listReq.flush({ ok: true, items: [{ id: 9, provider: 'OBSIDIAN', enabled: true, direction: 'BIDIRECTIONAL' }] });
    expect(component.noteSyncConnections.length).toBe(1);

    component.runNoteSyncAction(component.noteSyncConnections[0], 'pull');
    const pullReq = http.expectOne('/api/agents/chat/integrations/sync-connections/9/pull');
    expect(pullReq.request.method).toBe('POST');
    pullReq.flush({ ok: true });
    expect(component.notice).toContain('pull succeeded');
  });

  it('handles offline Crawl Manager NoteSync gracefully and saves local Obsidian vault profiles', () => {
    component.setTab('obsidian');
    http.expectOne('/api/agents/chat/integrations/sync-config').error(new ProgressEvent('error'), { status: 503 });
    expect(component.noteSyncReachable).toBeFalse();

    component.obsName = 'personal';
    component.obsVaultPath = '/notes/personal';
    component.saveObsidianVault();

    const saveReq = http.expectOne('/api/agents/chat/auth/obsidian');
    expect(saveReq.request.method).toBe('POST');
    expect(saveReq.request.body.name).toBe('personal');
    expect(saveReq.request.body.vaultPath).toBe('/notes/personal');
    saveReq.flush({ ok: true, message: 'Saved Obsidian vault.' });
    http.expectOne('/api/agents/chat/auth/status').flush(statusPayload);
  });

  it('saves and removes named ERP connections on the ERP tab', () => {
    component.setTab('erp');
    component.erpSourceType = 'ODATA';
    component.erpName = 'qa-odata';
    component.erpServiceRoot = 'https://qa.example.com/odata';
    component.erpUsername = 'svc';
    component.erpSecret = 'secret-pass';
    component.saveErpConnection();

    const saveReq = http.expectOne('/api/agents/chat/auth/erp');
    expect(saveReq.request.method).toBe('POST');
    expect(saveReq.request.body.sourceType).toBe('ODATA');
    expect(saveReq.request.body.name).toBe('qa-odata');
    saveReq.flush({ ok: true });
    http.expectOne('/api/agents/chat/auth/status').flush(statusPayload);

    component.removeErpConnection(component.erpConnections[0]);
    const removeReq = http.expectOne('/api/agents/chat/auth/erp/remove');
    expect(removeReq.request.method).toBe('POST');
    expect(removeReq.request.body).toEqual({ sourceType: 'ODATA', name: 'prod-odata' });
    removeReq.flush({ ok: true, removed: true });
    http.expectOne('/api/agents/chat/auth/status').flush(statusPayload);
  });
});
