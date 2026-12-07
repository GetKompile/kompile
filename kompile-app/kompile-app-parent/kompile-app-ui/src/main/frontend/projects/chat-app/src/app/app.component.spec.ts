/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */

import { BehaviorSubject, ReplaySubject } from 'rxjs';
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
});
