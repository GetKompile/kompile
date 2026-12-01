/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
import { Injectable } from '@angular/core';
import { HttpClient } from '@angular/common/http';
import { Observable } from 'rxjs';
import { BaseService } from '@shared/services/base.service';

export interface AuthCredentialInfo {
  providerId: string;
  name: string;
  type: string;
  identity?: string;
  status?: string;
  active: boolean;
}

export interface AuthProviderStatus {
  id: string;
  label: string;
  vendor: string;
  kind: 'native' | 'oauth' | 'api-key' | 'oauth+api-key' | string;
  oauthProvider?: string;
  connected: boolean;
  activeAccount?: string;
  knownAccounts?: string[];
  statusText: string;
  loginMethods: string[];
  supportsApiKey: boolean;
  interactiveLogin: boolean;
  credentials: AuthCredentialInfo[];
}

export interface AuthStatusResponse {
  ok: boolean;
  providers: AuthProviderStatus[];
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

@Injectable({ providedIn: 'root' })
export class HarnessAuthService extends BaseService {
  private readonly url = `${this.backendUrl}/agents/chat/auth`;

  constructor(private readonly http: HttpClient) {
    super();
  }

  getStatus(): Observable<AuthStatusResponse> {
    return this.http.get<AuthStatusResponse>(`${this.url}/status`);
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
  }): Observable<AuthLoginFlowSnapshot> {
    return this.http.post<AuthLoginFlowSnapshot>(`${this.url}/login/start`, options);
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
}
