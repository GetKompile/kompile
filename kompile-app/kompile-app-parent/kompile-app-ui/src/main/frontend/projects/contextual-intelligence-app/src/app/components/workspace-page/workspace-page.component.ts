/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */

import { CommonModule } from '@angular/common';
import { Component, OnDestroy, OnInit } from '@angular/core';
import { ActivatedRoute } from '@angular/router';
import { Subject } from 'rxjs';
import { takeUntil } from 'rxjs/operators';
import { GraphsHubComponent, GraphsSection } from '@shared/components/graphs-hub/graphs-hub.component';

/**
 * Top-level page wrapper for Contextual Intelligence sections (/explore, /ontology, /reasoning,
 * /audit, /graph, /knowledge-graph). Honors route data.section as well as ?nodeId= / ?focusNode=.
 */
@Component({
  selector: 'app-contextual-intelligence-workspace',
  standalone: true,
  imports: [CommonModule, GraphsHubComponent],
  template: `
    <app-graphs-hub
      [initialSection]="initialSection"
      [focusNodeId]="focusNodeId"
      [hideOuterChrome]="true">
    </app-graphs-hub>
  `
})
export class WorkspacePageComponent implements OnInit, OnDestroy {
  initialSection: GraphsSection | null = null;
  focusNodeId: string | null = null;

  private destroy$ = new Subject<void>();

  constructor(private route: ActivatedRoute) {}

  ngOnInit(): void {
    this.route.data
      .pipe(takeUntil(this.destroy$))
      .subscribe(data => {
        const sec = data['section'] as GraphsSection | undefined;
        this.initialSection = sec ?? null;
      });

    this.route.queryParamMap
      .pipe(takeUntil(this.destroy$))
      .subscribe(params => {
        this.focusNodeId = params.get('nodeId') ?? params.get('focusNode');
      });
  }

  ngOnDestroy(): void {
    this.destroy$.next();
    this.destroy$.complete();
  }
}
