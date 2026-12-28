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

describe('Kourier AppRoutingModule', () => {
  it('mounts inbox, calendar, and schedules routes only', () => {
    const paths = routes.map(r => r.path);
    expect(paths).toContain('inbox');
    expect(paths).toContain('calendar');
    expect(paths).toContain('schedules');
    expect(paths).not.toContain('chat');
    expect(paths).not.toContain('developer');
    expect(paths).not.toContain('enforcer');
  });
});
