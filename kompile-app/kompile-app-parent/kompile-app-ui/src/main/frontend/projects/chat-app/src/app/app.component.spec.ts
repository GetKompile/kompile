/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */

import { BehaviorSubject, of, ReplaySubject } from 'rxjs';
import { AppComponent } from './app.component';
import { AppConfig } from '@shared/services/config.service';

describe('Chat AppComponent harness companion module nav', () => {
  it('stays agnostic and exposes an external Contextual Intelligence link only when running', async () => {
    const configSubject = new BehaviorSubject<AppConfig>({
      appTitle: 'Kompile Chat',
      applicationName: 'kompile-chat-harness',
      mode: 'harness',
      graphAvailable: false,
      contextualIntelligenceRunning: false
    });
    const configLoadedSubject = new ReplaySubject<AppConfig>(1);
    configLoadedSubject.next(configSubject.getValue());

    const productStub: any = { load: () => Promise.resolve(null) };
    const routerStub: any = { navigateByUrl: () => Promise.resolve(true) };
    const configStub: any = {
      config$: configSubject.asObservable(),
      configLoaded$: configLoadedSubject.asObservable()
    };

    const app = new AppComponent(productStub, routerStub, configStub);
    await app.ngOnInit();

    const routesWithoutCi = app.visibleNavItems.map(item => item.route);
    expect(routesWithoutCi).toContain('/chat');
    expect(routesWithoutCi).toContain('/logs');
    expect(routesWithoutCi).toContain('/evals');
    expect(routesWithoutCi).toContain('/models');
    expect(routesWithoutCi).not.toContain('/graph');
    expect(routesWithoutCi).not.toContain('/fact-sheets');
    expect(app.visibleNavItems.some(item => Boolean(item.externalUrl))).toBeFalse();

    configSubject.next({
      ...configSubject.getValue(),
      graphAvailable: true,
      contextualIntelligenceRunning: true,
      contextualIntelligenceUrl: 'http://localhost:8083'
    });

    const itemsWithCi = app.visibleNavItems;
    expect(itemsWithCi.map(item => item.route)).not.toContain('/graph');
    expect(itemsWithCi.map(item => item.route)).not.toContain('/fact-sheets');
    const ciLink = itemsWithCi.find(item => item.label === 'Contextual Intelligence');
    expect(ciLink?.externalUrl).toBe('http://localhost:8083');

    app.ngOnDestroy();
  });

  it('shows Start Graphs, Start Code, and Start Kourier pills only when installed and stopped, and launches via ConfigService', async () => {
    const configSubject = new BehaviorSubject<AppConfig>({
      appTitle: 'Kompile Chat',
      applicationName: 'kompile-chat-harness',
      mode: 'harness',
      contextualIntelligenceInstalled: true,
      contextualIntelligenceRunning: false,
      codingToolsInstalled: true,
      codingToolsRunning: false,
      kourierInstalled: true,
      kourierRunning: false
    });
    const configLoadedSubject = new ReplaySubject<AppConfig>(1);
    configLoadedSubject.next(configSubject.getValue());

    const productStub: any = { load: () => Promise.resolve(null) };
    const routerStub: any = { navigateByUrl: () => Promise.resolve(true) };
    const launchCalls: string[] = [];
    const configStub: any = {
      config$: configSubject.asObservable(),
      configLoaded$: configLoadedSubject.asObservable(),
      launchCompanion: (mod: 'contextual-intelligence' | 'coding-tools' | 'kourier') => {
        launchCalls.push(mod);
        if (mod === 'kourier') {
          configSubject.next({
            ...configSubject.getValue(),
            kourierRunning: true,
            kourierUrl: 'http://localhost:8085'
          });
          return of({ ok: true, started: true, module: mod, url: 'http://localhost:8085' });
        }
        configSubject.next({
          ...configSubject.getValue(),
          contextualIntelligenceRunning: true,
          contextualIntelligenceUrl: 'http://localhost:8083'
        });
        return of({ ok: true, started: true, module: mod, url: 'http://localhost:8083' });
      }
    };

    const openSpy = spyOn(window, 'open').and.returnValue(null);
    const app = new AppComponent(productStub, routerStub, configStub);
    await app.ngOnInit();

    expect(app.showStartCiPill).toBeTrue();
    expect(app.showStartCodingToolsPill).toBeTrue();
    expect(app.showStartKourierPill).toBeTrue();

    app.startCompanion('contextual-intelligence');
    expect(launchCalls).toEqual(['contextual-intelligence']);
    expect(openSpy).toHaveBeenCalledWith('http://localhost:8083', '_blank', 'noopener');
    expect(app.showStartCiPill).toBeFalse();
    expect(app.showStartCodingToolsPill).toBeTrue();
    expect(app.showStartKourierPill).toBeTrue();

    app.startCompanion('kourier');
    expect(launchCalls).toEqual(['contextual-intelligence', 'kourier']);
    expect(openSpy).toHaveBeenCalledWith('http://localhost:8085', '_blank', 'noopener');
    expect(app.showStartKourierPill).toBeFalse();
    const kourierLink = app.visibleNavItems.find(item => item.label === 'Kourier');
    expect(kourierLink?.externalUrl).toBe('http://localhost:8085');

    app.ngOnDestroy();
  });
});
