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
import { CommonModule } from '@angular/common';
import { BrowserModule } from '@angular/platform-browser';
import { BrowserAnimationsModule } from '@angular/platform-browser/animations';
import { HttpClientModule, HTTP_INTERCEPTORS } from '@angular/common/http';
import { FormsModule } from '@angular/forms';

import { MatButtonModule } from '@angular/material/button';
import { MatIconModule } from '@angular/material/icon';
import { MatSnackBarModule } from '@angular/material/snack-bar';
import { MatTooltipModule } from '@angular/material/tooltip';

import { HttpErrorInterceptor } from '@shared/services/http-error.interceptor';
import { CURRENT_SERVICE_PERSONA, ServiceEndpointRoutingModule } from '@shared/services/service-endpoint-routing';
import { AppShellComponent } from '@shared/components/app-shell/app-shell.component';
import { CommunityCtaComponent } from './components/community-cta/community-cta.component';
import { LiveRefreshBarComponent } from './components/live-refresh-bar/live-refresh-bar.component';
import { AppRoutingModule } from './app-routing.module';
import { AppComponent } from './app.component';

@NgModule({
  declarations: [
    AppComponent
  ],
  imports: [
    CommonModule,
    BrowserModule,
    BrowserAnimationsModule,
    HttpClientModule,
    FormsModule,
    MatButtonModule,
    MatIconModule,
    MatSnackBarModule,
    MatTooltipModule,
    ServiceEndpointRoutingModule,
    AppShellComponent,
    CommunityCtaComponent,
    LiveRefreshBarComponent,
    AppRoutingModule
  ],
  providers: [
    {
      provide: CURRENT_SERVICE_PERSONA,
      useValue: 'coding-tools'
    },
    {
      provide: HTTP_INTERCEPTORS,
      useClass: HttpErrorInterceptor,
      multi: true
    }
  ],
  bootstrap: [AppComponent]
})
export class AppModule {}
