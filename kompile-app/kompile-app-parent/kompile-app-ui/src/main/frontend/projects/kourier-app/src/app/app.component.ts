/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */

import { Component } from '@angular/core';
import { ShellNavItem } from '@shared/components/app-shell/app-shell.component';

/**
 * Kourier root (:8085) — standalone companion SPA alongside the Kompile Web Harness
 * providing multi-peer scheduling, calendar reminders, blocked & concluded agent cards,
 * shared inboxes, and one-click Web Harness auto-connect.
 */
@Component({
  standalone: false,
  selector: 'app-root',
  template: `
    <app-shell
      persona="kourier"
      [navItems]="navItems"
      [legacyKeyMap]="legacyKeyMap"
      [showProjectExplorer]="false">
    </app-shell>
  `
})
export class AppComponent {
  readonly navItems: ShellNavItem[] = [
    { label: 'Shared Inbox', shortLabel: 'Inbox',     icon: 'inbox',          route: '/inbox' },
    { label: 'Calendar',     shortLabel: 'Calendar',  icon: 'calendar_month', route: '/calendar' },
    { label: 'Schedules',    shortLabel: 'Schedules', icon: 'schedule',       route: '/schedules' }
  ];

  readonly legacyKeyMap: Record<string, string> = {
    inbox: '/inbox',
    calendar: '/calendar',
    schedules: '/schedules'
  };
}
