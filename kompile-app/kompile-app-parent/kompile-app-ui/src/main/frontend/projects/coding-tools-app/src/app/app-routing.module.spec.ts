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

describe('coding-tools-app routing', () => {
  const paths = routes.map(r => r.path);

  it('registers PR reviews, GitHub PRs, drafts, diff index, builds, script runs, file context, git history, and code explorer routes', () => {
    expect(paths).toContain('reviews');
    expect(paths).toContain('reviews/:sessionId');
    expect(paths).toContain('github');
    expect(paths).toContain('drafts');
    expect(paths).toContain('drafts/:draftId');
    expect(paths).toContain('diffs');
    expect(paths).toContain('builds');
    expect(paths).toContain('scripts');
    expect(paths).toContain('context');
    expect(paths).toContain('git');
    expect(paths).toContain('code');
  });

  it('excludes admin, chat, and crawl routes to enforce persona boundary', () => {
    expect(paths).not.toContain('chat');
    expect(paths).not.toContain('crawl');
    expect(paths).not.toContain('developer');
    expect(paths).not.toContain('enforcer');
  });
});
