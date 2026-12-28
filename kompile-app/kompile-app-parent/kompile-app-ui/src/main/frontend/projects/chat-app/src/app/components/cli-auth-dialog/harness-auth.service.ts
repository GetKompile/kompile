/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
import { Injectable } from '@angular/core';
import { HttpClient } from '@angular/common/http';
import { Observable } from 'rxjs';
import { tap, timeout } from 'rxjs/operators';
import { BaseService } from '@shared/services/base.service';

export interface AuthCredentialInfo {
  providerId: string;
  name: string;
  type: string;
  identity?: string;
  status?: string;
  active: boolean;
}

export interface AuthClientRegistration {
  configured: boolean;
  source: 'store' | 'env' | 'none' | string;
  requiresClientId: boolean;
  requiresClientSecret: boolean;
  requiresTenantId: boolean;
  hasClientSecret?: boolean;
  clientIdPreview?: string;
  tenantId?: string;
  setupHint?: string;
  redirectUri?: string;
  envVar?: string;
}

export interface AuthProviderStatus {
  id: string;
  label: string;
  vendor: string;
  category?: 'llm' | 'integration' | string;
  kind: 'native' | 'oauth' | 'api-key' | 'oauth+api-key' | string;
  oauthProvider?: string;
  connected: boolean;
  activeAccount?: string;
  knownAccounts?: string[];
  statusText: string;
  loginMethods: string[];
  supportsApiKey: boolean;
  apiKeyLabel?: string;
  interactiveLogin: boolean;
  harnessCommand?: string;
  harnessInstalled?: boolean;
  clientRegistration?: AuthClientRegistration;
  credentials: AuthCredentialInfo[];
}

export interface CliHarnessStatus {
  id: string;
  vendorId?: string;
  name: string;
  displayName: string;
  command: string;
  description?: string;
  installed: boolean;
  managedByKompile: boolean;
  installLocation: 'kompile-managed' | 'custom' | 'external' | 'desktop-app' | 'not-installed' | string;
  binaryPath?: string;
  desktopAppPath?: string;
  desktopInstalled?: boolean;
  configuredBinaryPath?: string;
  configuredDataDir?: string;
  resolvedDataDir?: string;
  chatStoreAvailable?: boolean;
  chatSessionCount?: number;
  chatStoreReason?: string;
  managedDir?: string;
  sizeBytes: number;
  sizeFormatted?: string;
  version?: string;
  installCommand?: string;
  updateCommand?: string;
  loginHint?: string;
  canInstall: boolean;
  canUpdate: boolean;
  canUninstall: boolean;
}

export interface VendorChatSourceStatus {
  id: string;
  vendorId: string;
  displayName: string;
  available: boolean;
  sessionCount: number;
  resolvedDataDir?: string;
  configuredDataDir?: string;
  configuredBinaryPath?: string;
  reason?: string;
}

export interface VendorPathsResponse {
  ok: boolean;
  vendor?: string;
  reset?: boolean;
  dataDir?: string;
  binaryPath?: string;
  vendorPathsFile?: string;
  message?: string;
  error?: string;
}

export interface HarnessActionResponse {
  ok: boolean;
  action?: string;
  harness?: string;
  displayName?: string;
  installed?: boolean;
  alreadyInstalled?: boolean;
  updated?: boolean;
  managedByKompile?: boolean;
  binaryPath?: string;
  managedDir?: string;
  previousVersion?: string;
  version?: string;
  sizeBytes?: number;
  sizeFormatted?: string;
  loginHint?: string;
  message?: string;
  error?: string;
  output?: string[];
}

export interface ErpConnectionStatus {
  sourceType: string;
  name: string;
  serviceRoot?: string;
  tenant?: string;
  username?: string;
  authMode?: string;
  expiresAt?: number;
  expired?: boolean;
  error?: string;
}

export interface ObsidianVaultStatus {
  name: string;
  vaultPath: string;
  restApiUrl: string;
  enabled: boolean;
  autoWatch: boolean;
  syncIntervalMinutes: number;
  hasRestApiToken: boolean;
  vaultPathExists?: boolean;
}

export interface NoteSyncServerConfig {
  obsidianEnabled?: boolean;
  obsidianFileWatchEnabled?: boolean;
  notionEnabled?: boolean;
  schedulerEnabled?: boolean;
  schedulerCheckIntervalMs?: number;
}

export interface NoteSyncConnectionSummary {
  id: number;
  provider?: string;
  externalScope?: string;
  direction?: string;
  enabled?: boolean;
  status?: string;
}

export interface NoteSyncConnectionsResponse {
  ok?: boolean;
  items?: NoteSyncConnectionSummary[];
}

export interface AuthStatusDiagnostics {
  phase?: string;
  elapsedMs?: number;
  phaseElapsedMs?: number;
  os?: string;
  arch?: string;
  inFlight?: boolean;
  hasCachedStatus?: boolean;
  workerAlive?: boolean;
  workerUnsupported?: boolean;
  launcher?: string;
  workerPid?: number;
  workerProcessAlive?: boolean;
  workerExitCode?: number;
  workerNote?: string;
  workerStderr?: string;
  workerStdout?: string;
  fallbackPid?: number;
  fallbackProcessAlive?: boolean;
  fallbackExitCode?: number;
  fallbackNote?: string;
  fallbackStderr?: string;
  fallbackStdout?: string;
  error?: string;
  events?: string[];
}

export interface AuthStatusResponse {
  ok: boolean;
  providers: AuthProviderStatus[];
  erpSourceTypes?: string[];
  erpConnections?: ErpConnectionStatus[];
  obsidianVaults?: ObsidianVaultStatus[];
  harnesses?: CliHarnessStatus[];
  vendorChatSources?: VendorChatSourceStatus[];
  managedHarnessesRoot?: string;
  vendorPathsFile?: string;
  harnessesWarning?: string;
  error?: string;
}

export interface AuthDeviceCode {
  userCode: string;
  verificationUri: string;
  intervalSeconds?: number;
  expiresInSeconds?: number;
}

export interface AuthPrompt {
  promptId: string;
  message: string;
  secret: boolean;
}

export interface AuthLoginFlowSnapshot {
  flowId: string;
  provider: string;
  done: boolean;
  ok: boolean;
  exitCode?: number;
  authorizationUrl?: string;
  instructions?: string;
  deviceCode?: AuthDeviceCode;
  prompt?: AuthPrompt;
  account?: string;
  message?: string;
  messages: string[];
}

export interface AuthActionResponse {
  ok: boolean;
  provider?: string;
  credentialName?: string;
  removed?: boolean;
  message?: string;
  error?: string;
}

export interface IntegrationTestResponse {
  ok: boolean;
  sourceType: string;
  locator?: string;
  exitCode: number;
  summary?: string;
  output?: string;
  stderr?: string;
  error?: string;
}

@Injectable({ providedIn: 'root' })
export class HarnessAuthService extends BaseService {
  private readonly url = `${this.backendUrl}/agents/chat/auth`;
  private readonly integrationsUrl = `${this.backendUrl}/agents/chat/integrations`;
  private cachedStatus: AuthStatusResponse | null = null;

  constructor(private readonly http: HttpClient) {
    super();
  }

  getCachedStatus(): AuthStatusResponse | null {
    return this.cachedStatus;
  }

  clearStatusCache(): void {
    this.cachedStatus = null;
  }

  static readonly STATUS_TIMEOUT_MS = 55_000;
  static readonly DIAGNOSTICS_TIMEOUT_MS = 5_000;

  getStatus(refresh = false): Observable<AuthStatusResponse> {
    const endpoint = refresh ? `${this.url}/status?refresh=true` : `${this.url}/status`;
    return this.http.get<AuthStatusResponse>(endpoint).pipe(
      timeout(HarnessAuthService.STATUS_TIMEOUT_MS),
      tap(res => {
        if (res?.ok) {
          this.cachedStatus = res;
        }
      })
    );
  }

  getDiagnostics(): Observable<AuthStatusDiagnostics> {
    return this.http.get<AuthStatusDiagnostics>(`${this.url}/diagnostics`).pipe(
      timeout(HarnessAuthService.DIAGNOSTICS_TIMEOUT_MS)
    );
  }

  saveApiKey(provider: string, apiKey: string, credentialName?: string, activate = true): Observable<AuthActionResponse> {
    return this.http.post<AuthActionResponse>(`${this.url}/api-key`, {
      provider,
      credentialName: credentialName?.trim() || null,
      apiKey,
      activate
    });
  }

  switchCredential(provider: string, credentialName: string): Observable<AuthActionResponse> {
    return this.http.post<AuthActionResponse>(`${this.url}/switch`, { provider, credentialName });
  }

  logout(provider: string, credentialName?: string): Observable<AuthActionResponse> {
    return this.http.post<AuthActionResponse>(`${this.url}/logout`, {
      provider,
      credentialName: credentialName?.trim() || null
    });
  }

  startLogin(options: {
    provider: string;
    method?: string;
    credentialName?: string;
    manual?: boolean;
    enterpriseDomain?: string;
    gateway?: string;
    scopes?: string;
  }): Observable<AuthLoginFlowSnapshot> {
    return this.http.post<AuthLoginFlowSnapshot>(`${this.url}/login/start`, options);
  }

  testIntegration(options: {
    sourceType: string;
    locator?: string;
    maxDocuments?: number;
  }): Observable<IntegrationTestResponse> {
    return this.http.post<IntegrationTestResponse>(`${this.url}/test-integration`, options);
  }

  pollLogin(flowId: string): Observable<AuthLoginFlowSnapshot> {
    return this.http.get<AuthLoginFlowSnapshot>(`${this.url}/login/${encodeURIComponent(flowId)}`);
  }

  replyLogin(flowId: string, promptId: string, value: string): Observable<AuthLoginFlowSnapshot> {
    return this.http.post<AuthLoginFlowSnapshot>(`${this.url}/login/${encodeURIComponent(flowId)}/reply`, {
      promptId,
      value
    });
  }

  cancelLogin(flowId: string): Observable<AuthLoginFlowSnapshot> {
    return this.http.post<AuthLoginFlowSnapshot>(`${this.url}/login/${encodeURIComponent(flowId)}/cancel`, {});
  }

  saveClientRegistration(options: {
    provider: string;
    clientId?: string;
    clientSecret?: string;
    tenantId?: string;
  }): Observable<AuthActionResponse> {
    return this.http.post<AuthActionResponse>(`${this.url}/client`, {
      provider: options.provider,
      clientId: options.clientId?.trim() || null,
      clientSecret: options.clientSecret?.trim() || null,
      tenantId: options.tenantId?.trim() || null
    });
  }

  removeClientRegistration(provider: string): Observable<AuthActionResponse> {
    return this.http.post<AuthActionResponse>(`${this.url}/client/remove`, { provider });
  }

  saveErpConnection(options: {
    sourceType: string;
    name: string;
    serviceRoot: string;
    tenant?: string;
    username?: string;
    secret: string;
    expiresAt?: number;
  }): Observable<AuthActionResponse> {
    return this.http.post<AuthActionResponse>(`${this.url}/erp`, {
      sourceType: options.sourceType,
      name: options.name.trim(),
      serviceRoot: options.serviceRoot.trim(),
      tenant: options.tenant?.trim() || null,
      username: options.username?.trim() || null,
      secret: options.secret,
      expiresAt: options.expiresAt || null
    });
  }

  removeErpConnection(sourceType: string, name: string): Observable<AuthActionResponse> {
    return this.http.post<AuthActionResponse>(`${this.url}/erp/remove`, { sourceType, name });
  }

  saveObsidianVault(options: {
    name: string;
    vaultPath?: string;
    restApiUrl?: string;
    restApiToken?: string;
    enabled?: boolean;
    autoWatch?: boolean;
    syncIntervalMinutes?: number;
  }): Observable<AuthActionResponse> {
    return this.http.post<AuthActionResponse>(`${this.url}/obsidian`, {
      name: options.name.trim(),
      vaultPath: options.vaultPath?.trim() || null,
      restApiUrl: options.restApiUrl?.trim() || null,
      restApiToken: options.restApiToken?.trim() || null,
      enabled: options.enabled ?? true,
      autoWatch: options.autoWatch ?? true,
      syncIntervalMinutes: options.syncIntervalMinutes ?? 15
    });
  }

  removeObsidianVault(name: string): Observable<AuthActionResponse> {
    return this.http.post<AuthActionResponse>(`${this.url}/obsidian/remove`, { name });
  }

  installHarness(harness: string, force = false): Observable<HarnessActionResponse> {
    return this.http.post<HarnessActionResponse>(`${this.url}/harnesses/install`, { harness, force });
  }

  updateHarness(harness: string): Observable<HarnessActionResponse> {
    return this.http.post<HarnessActionResponse>(`${this.url}/harnesses/update`, { harness });
  }

  uninstallHarness(harness: string): Observable<HarnessActionResponse> {
    return this.http.post<HarnessActionResponse>(`${this.url}/harnesses/uninstall`, { harness });
  }

  saveVendorPaths(options: {
    vendor: string;
    dataDir?: string;
    binaryPath?: string;
    reset?: boolean;
  }): Observable<VendorPathsResponse> {
    return this.http.post<VendorPathsResponse>(`${this.url}/harnesses/paths`, {
      vendor: options.vendor,
      dataDir: options.dataDir !== undefined ? options.dataDir : null,
      binaryPath: options.binaryPath !== undefined ? options.binaryPath : null,
      reset: Boolean(options.reset)
    });
  }

  getNoteSyncConfig(): Observable<NoteSyncServerConfig> {
    return this.http.get<NoteSyncServerConfig>(`${this.integrationsUrl}/sync-config`);
  }

  updateNoteSyncConfig(patch: NoteSyncServerConfig): Observable<NoteSyncServerConfig> {
    return this.http.put<NoteSyncServerConfig>(`${this.integrationsUrl}/sync-config`, patch);
  }

  listNoteSyncConnections(factSheetId: number): Observable<NoteSyncConnectionsResponse> {
    return this.http.get<NoteSyncConnectionsResponse>(
      `${this.integrationsUrl}/sync-connections`,
      { params: { factSheetId: String(factSheetId) } }
    );
  }

  testNoteSyncConnection(connectionId: number): Observable<Record<string, unknown>> {
    return this.http.post<Record<string, unknown>>(
      `${this.integrationsUrl}/sync-connections/${encodeURIComponent(String(connectionId))}/test`,
      {}
    );
  }

  pullNoteSyncConnection(connectionId: number): Observable<Record<string, unknown>> {
    return this.http.post<Record<string, unknown>>(
      `${this.integrationsUrl}/sync-connections/${encodeURIComponent(String(connectionId))}/pull`,
      {}
    );
  }

  triggerNoteSyncConnection(connectionId: number): Observable<Record<string, unknown>> {
    return this.http.post<Record<string, unknown>>(
      `${this.integrationsUrl}/sync-connections/${encodeURIComponent(String(connectionId))}/sync`,
      {}
    );
  }
}
