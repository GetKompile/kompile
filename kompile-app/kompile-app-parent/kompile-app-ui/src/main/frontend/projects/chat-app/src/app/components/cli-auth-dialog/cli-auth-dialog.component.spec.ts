/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
import { HttpClientTestingModule, HttpTestingController } from '@angular/common/http/testing';
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { MAT_DIALOG_DATA, MatDialogRef } from '@angular/material/dialog';
import { NoopAnimationsModule } from '@angular/platform-browser/animations';
import { backendUrl } from '@shared/services/base.service';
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
    ],
    managedHarnessesRoot: '/home/user/.kompile/harnesses',
    harnesses: [
      {
        id: 'claude-cli',
        name: 'claude-cli',
        displayName: 'Claude Code',
        command: 'claude',
        description: 'Anthropic Claude Code CLI',
        installed: true,
        managedByKompile: true,
        installLocation: 'kompile-managed',
        binaryPath: '/home/user/.kompile/harnesses/claude-cli/bin/claude',
        managedDir: '/home/user/.kompile/harnesses/claude-cli',
        sizeBytes: 4096,
        sizeFormatted: '4.0 KiB',
        version: '1.0.42',
        loginHint: 'claude auth login',
        canInstall: true,
        canUpdate: true,
        canUninstall: true
      },
      {
        id: 'gemini-cli',
        name: 'gemini-cli',
        displayName: 'Gemini',
        command: 'gemini',
        description: 'Google Gemini CLI',
        installed: false,
        managedByKompile: false,
        installLocation: 'not-installed',
        managedDir: '/home/user/.kompile/harnesses/gemini-cli',
        sizeBytes: 0,
        sizeFormatted: '0 B',
        loginHint: 'gemini',
        canInstall: true,
        canUpdate: false,
        canUninstall: false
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
    http.expectOne(backendUrl + '/agents/chat/auth/status').flush(statusPayload);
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

    const saveReq = http.expectOne(backendUrl + '/agents/chat/auth/client');
    expect(saveReq.request.method).toBe('POST');
    expect(saveReq.request.body).toEqual({
      provider: 'reddit',
      clientId: 'reddit-cid',
      clientSecret: 'reddit-secret',
      tenantId: null
    });
    saveReq.flush({ ok: true, message: 'Saved OAuth application registration for reddit.' });
    http.expectOne(backendUrl + '/agents/chat/auth/status').flush(statusPayload);
    expect(component.changed).toBeTrue();
  });

  it('loads and updates Crawl Manager NoteSync config and runs connection actions on the Obsidian tab', () => {
    component.setTab('obsidian');
    fixture.detectChanges();

    const cfgReq = http.expectOne(backendUrl + '/agents/chat/integrations/sync-config');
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
    const putReq = http.expectOne(backendUrl + '/agents/chat/integrations/sync-config');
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
    const listReq = http.expectOne(backendUrl + '/agents/chat/integrations/sync-connections?factSheetId=4');
    listReq.flush({ ok: true, items: [{ id: 9, provider: 'OBSIDIAN', enabled: true, direction: 'BIDIRECTIONAL' }] });
    expect(component.noteSyncConnections.length).toBe(1);

    component.runNoteSyncAction(component.noteSyncConnections[0], 'pull');
    const pullReq = http.expectOne(backendUrl + '/agents/chat/integrations/sync-connections/9/pull');
    expect(pullReq.request.method).toBe('POST');
    pullReq.flush({ ok: true });
    expect(component.notice).toContain('pull succeeded');
  });

  it('handles offline Crawl Manager NoteSync gracefully and saves local Obsidian vault profiles', () => {
    component.setTab('obsidian');
    http.expectOne(backendUrl + '/agents/chat/integrations/sync-config').error(new ProgressEvent('error'), { status: 503 });
    expect(component.noteSyncReachable).toBeFalse();

    component.obsName = 'personal';
    component.obsVaultPath = '/notes/personal';
    component.saveObsidianVault();

    const saveReq = http.expectOne(backendUrl + '/agents/chat/auth/obsidian');
    expect(saveReq.request.method).toBe('POST');
    expect(saveReq.request.body.name).toBe('personal');
    expect(saveReq.request.body.vaultPath).toBe('/notes/personal');
    saveReq.flush({ ok: true, message: 'Saved Obsidian vault.' });
    http.expectOne(backendUrl + '/agents/chat/auth/status').flush(statusPayload);
  });

  it('saves and removes named ERP connections on the ERP tab', () => {
    component.setTab('erp');
    component.erpSourceType = 'ODATA';
    component.erpName = 'qa-odata';
    component.erpServiceRoot = 'https://qa.example.com/odata';
    component.erpUsername = 'svc';
    component.erpSecret = 'secret-pass';
    component.saveErpConnection();

    const saveReq = http.expectOne(backendUrl + '/agents/chat/auth/erp');
    expect(saveReq.request.method).toBe('POST');
    expect(saveReq.request.body.sourceType).toBe('ODATA');
    expect(saveReq.request.body.name).toBe('qa-odata');
    saveReq.flush({ ok: true });
    http.expectOne(backendUrl + '/agents/chat/auth/status').flush(statusPayload);

    component.removeErpConnection(component.erpConnections[0]);
    const removeReq = http.expectOne(backendUrl + '/agents/chat/auth/erp/remove');
    expect(removeReq.request.method).toBe('POST');
    expect(removeReq.request.body).toEqual({ sourceType: 'ODATA', name: 'prod-odata' });
    removeReq.flush({ ok: true, removed: true });
    http.expectOne(backendUrl + '/agents/chat/auth/status').flush(statusPayload);
  });

  it('detects missing vs installed 3rd-party harnesses and supports install, update, and uninstall', () => {
    expect(component.harnesses.length).toBe(2);
    expect(component.installedHarnessCount).toBe(1);

    component.setTab('harnesses');
    fixture.detectChanges();

    const host: HTMLElement = fixture.nativeElement;
    expect(host.querySelector('[data-testid="harnesses-panel"]')).toBeTruthy();
    expect(host.querySelector('[data-testid="harness-install-gemini"]')).toBeTruthy();
    expect(host.querySelector('[data-testid="harness-update-claude"]')).toBeTruthy();
    expect(host.querySelector('[data-testid="harness-uninstall-claude"]')).toBeTruthy();

    // Install missing harness (gemini)
    component.installHarness(component.harnesses[1], false);
    const installReq = http.expectOne(backendUrl + '/agents/chat/auth/harnesses/install');
    expect(installReq.request.method).toBe('POST');
    expect(installReq.request.body).toEqual({ harness: 'gemini', force: false });
    installReq.flush({
      ok: true,
      harness: 'gemini',
      installed: true,
      managedByKompile: true,
      message: 'Installed Gemini under ~/.kompile/harnesses/gemini-cli.',
      output: ['Installing Gemini...']
    });
    http.expectOne(backendUrl + '/agents/chat/auth/status').flush(statusPayload);
    expect(component.harnessOutput['gemini']).toEqual(['Installing Gemini...']);
    expect(component.changed).toBeTrue();

    // Update installed harness (claude)
    component.updateHarness(component.harnesses[0]);
    const updateReq = http.expectOne(backendUrl + '/agents/chat/auth/harnesses/update');
    expect(updateReq.request.method).toBe('POST');
    expect(updateReq.request.body).toEqual({ harness: 'claude' });
    updateReq.flush({ ok: true, harness: 'claude', updated: true, message: 'Updated Claude Code.' });
    http.expectOne(backendUrl + '/agents/chat/auth/status').flush(statusPayload);

    // Uninstall Kompile-managed harness (claude)
    component.uninstallHarness(component.harnesses[0]);
    const uninstallReq = http.expectOne(backendUrl + '/agents/chat/auth/harnesses/uninstall');
    expect(uninstallReq.request.method).toBe('POST');
    expect(uninstallReq.request.body).toEqual({ harness: 'claude' });
    uninstallReq.flush({ ok: true, harness: 'claude', installed: false, message: 'Removed Kompile-managed Claude Code.' });
    http.expectOne(backendUrl + '/agents/chat/auth/status').flush(statusPayload);

    // Save and reset custom vendor install/chat paths
    component.vendorBinaryInputs['claude-code'] = 'C:\\tools\\claude.exe';
    component.vendorDataInputs['claude-code'] = 'C:\\Users\\me\\.claude';
    component.saveVendorPaths('claude-code', 'Claude Code');
    const pathSaveReq = http.expectOne(backendUrl + '/agents/chat/auth/harnesses/paths');
    expect(pathSaveReq.request.method).toBe('POST');
    expect(pathSaveReq.request.body).toEqual({
      vendor: 'claude-code',
      dataDir: 'C:\\Users\\me\\.claude',
      binaryPath: 'C:\\tools\\claude.exe',
      reset: false
    });
    pathSaveReq.flush({ ok: true, vendor: 'claude-code', message: 'Saved custom paths for claude-code.' });
    http.expectOne(backendUrl + '/agents/chat/auth/status?refresh=true').flush(statusPayload);

    component.resetVendorPaths('claude-code', 'Claude Code');
    const pathResetReq = http.expectOne(backendUrl + '/agents/chat/auth/harnesses/paths');
    expect(pathResetReq.request.body.reset).toBeTrue();
    pathResetReq.flush({ ok: true, vendor: 'claude-code', reset: true });
    http.expectOne(backendUrl + '/agents/chat/auth/status?refresh=true').flush(statusPayload);
  });

  it('shows loading state while fetching status and offers inline Retry after failure or timeout', () => {
    component.providers = [];
    component.selected = null;
    component.error = '';
    component.loadStatus(undefined, true);
    fixture.detectChanges();

    const loadingEl = fixture.nativeElement.querySelector('[data-testid="auth-loading-state"]') as HTMLElement | null;
    expect(loadingEl?.textContent).toContain('Loading provider accounts');

    const failedReq = http.expectOne(backendUrl + '/agents/chat/auth/status?refresh=true');
    failedReq.flush(
      {
        message: "Kompile CLI auth status timed out after 50s in phase 'worker-await-ready'",
        diagnostics: {
          phase: 'worker-await-ready',
          elapsedMs: 50012,
          os: 'Windows 11',
          arch: 'amd64',
          launcher: 'C:\\Users\\me\\.kompile\\bin\\kompile.exe',
          workerNote: 'did not emit ready within 25s (still alive)',
          workerStderr: '[auth-probe] status start os=Windows 11',
          events: ['+0ms: phase -> resolving-launcher', '+12ms: phase -> worker-await-ready']
        }
      },
      { status: 503, statusText: 'Service Unavailable' }
    );
    fixture.detectChanges();

    expect(component.loadingStatus).toBeFalse();
    expect(component.error).toContain('worker-await-ready');
    const diagBox = fixture.nativeElement.querySelector('[data-testid="auth-diagnostics-box"]') as HTMLElement | null;
    expect(diagBox?.textContent).toContain('Windows 11');
    expect(diagBox?.textContent).toContain('kompile.exe');
    expect(diagBox?.textContent).toContain('did not emit ready within 25s');
    expect(diagBox?.textContent).toContain('[auth-probe] status start os=Windows 11');
    const retryBtn = fixture.nativeElement.querySelector('[data-testid="auth-retry-btn"]') as HTMLButtonElement | null;
    expect(retryBtn).toBeTruthy();

    retryBtn!.click();
    fixture.detectChanges();
    http.expectOne(backendUrl + '/agents/chat/auth/status?refresh=true').flush(statusPayload);
    fixture.detectChanges();

    expect(component.error).toBe('');
    expect(component.statusDiagnostics).toBeNull();
    expect(component.providers.length).toBe(2);
    expect((component as any).errorMessage({ name: 'TimeoutError' }, 'fallback')).toContain('Timed out');
  });
});
