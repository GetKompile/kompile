/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */

import { NgModule } from '@angular/core';
import { RouterModule, Routes } from '@angular/router';

import { InboxPageComponent } from './components/inbox-page/inbox-page.component';
import { CalendarPageComponent } from './components/calendar-page/calendar-page.component';
import { SchedulesPageComponent } from './components/schedules-page/schedules-page.component';

/**
 * Kourier routes (:8085) — Shared Inbox & Blocked/Concluded Agent Cards, Calendar, and
 * Recurring Tasks & Reminders across all connected peers.
 */
export const routes: Routes = [
  { path: '', redirectTo: 'inbox', pathMatch: 'full' },

  { path: 'inbox',     component: InboxPageComponent,     title: 'Kompile Kourier — Shared Inbox' },
  { path: 'calendar',  component: CalendarPageComponent,  title: 'Kompile Kourier — Calendar' },
  { path: 'schedules', component: SchedulesPageComponent, title: 'Kompile Kourier — Schedules & Reminders' },

  { path: '**', redirectTo: 'inbox' }
];

@NgModule({
  imports: [RouterModule.forRoot(routes, { useHash: true })],
  exports: [RouterModule]
})
export class AppRoutingModule {}
