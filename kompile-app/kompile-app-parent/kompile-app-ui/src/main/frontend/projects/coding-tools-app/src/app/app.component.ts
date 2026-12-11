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
 * Coding Tools root (:8084) — standalone companion SPA alongside the Kompile Web Harness
 * providing a GitHub-like pull-request/diff/draft reviewer, Diff Index explorer, Git History,
 * and structural Code Index explorer.
 *
 * Cross-application peer navigation tabs (Chat / Contextual Intelligence / Crawl Manager)
 * and 1-click peer launch pills are provided automatically by {@link AppShellComponent} via
 * {@link AppInteropService}.
 */
@Component({
  standalone: false,
  selector: 'app-root',
  template: `
    <app-shell
      persona="coding-tools"
      [navItems]="navItems"
      [legacyKeyMap]="legacyKeyMap"
      [showProjectExplorer]="false">
      <div shell-header-actions>
        <app-community-cta></app-community-cta>
      </div>
    </app-shell>
    <app-live-refresh-bar></app-live-refresh-bar>
  `
})
export class AppComponent {
  readonly navItems: ShellNavItem[] = [
    { label: 'Pull Requests',   shortLabel: 'PRs',        icon: 'rate_review', route: '/reviews' },
    { label: 'GitHub PRs',      shortLabel: 'GitHub',     icon: 'merge_type',  route: '/github' },
    { label: 'Drafts',          shortLabel: 'Drafts',     icon: 'edit_note',   route: '/drafts' },
    { label: 'Diff Index',      shortLabel: 'Diffs',      icon: 'difference',  route: '/diffs' },
    { label: 'Builds',          shortLabel: 'Builds',     icon: 'build',       route: '/builds' },
    { label: 'Test Milestones', shortLabel: 'Milestones', icon: 'flag',        route: '/milestones' },
    { label: 'Script Runs',     shortLabel: 'Scripts',    icon: 'terminal',    route: '/scripts' },
    { label: 'File Context',    shortLabel: 'Context',    icon: 'article',     route: '/context' },
    { label: 'Git History',     shortLabel: 'Git',        icon: 'history',     route: '/git' },
    { label: 'Code Explorer',   shortLabel: 'Code',       icon: 'code',        route: '/code' }
  ];

  readonly legacyKeyMap: Record<string, string> = {
    reviews: '/reviews',
    github: '/github',
    diffs: '/diffs',
    builds: '/builds',
    milestones: '/milestones',
    scripts: '/scripts',
    drafts: '/drafts',
    context: '/context',
    git: '/git',
    code: '/code'
  };
}
