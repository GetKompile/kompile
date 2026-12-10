/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */

import { routes } from './app-routing.module';

describe('contextual-intelligence-app routes', () => {
  const paths = routes.map(r => r.path);

  it('mounts ask, build, graphs, kgraph, ontology, reasoning, audit, fact-sheets, grounding, and simulator routes', () => {
    for (const required of ['ask', 'build', 'explore', 'kgraph', 'ontology', 'reasoning', 'audit', 'fact-sheets', 'graph', 'grounding', 'graph-simulator']) {
      expect(paths).toContain(required);
    }
  });

  it('excludes chat, crawl, developer, agents, and enforcer routes', () => {
    for (const forbidden of ['chat', 'crawl', 'developer', 'agents', 'enforcer', 'play', 'single-chat']) {
      expect(paths).not.toContain(forbidden);
    }
  });

  it('defaults to /explore', () => {
    const empty = routes.find(r => r.path === '');
    expect(empty?.redirectTo).toBe('explore');
  });
});
