/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */

import { TestBed } from '@angular/core/testing';
import { NoopAnimationsModule } from '@angular/platform-browser/animations';
import { ActivatedRoute, Router, convertToParamMap } from '@angular/router';
import { provideHttpClient } from '@angular/common/http';
import { provideHttpClientTesting } from '@angular/common/http/testing';
import { BehaviorSubject, of } from 'rxjs';
import { GraphQaPanelComponent } from './graph-qa-panel.component';
import { GraphRagService } from '../../services/graph-rag.service';
import { KbGroundingService } from '../../services/kb-grounding.service';
import { FactSheetService } from '../../services/fact-sheet.service';

describe('GraphQaPanelComponent', () => {
  it('runs GraphRAG search with active fact sheet and renders grounded answer and entities', () => {
    const graphRagSpy = jasmine.createSpyObj<GraphRagService>('GraphRagService', ['getInfo', 'search']);
    graphRagSpy.getInfo.and.returnValue(of({ available: true, type: 'matrix' }));
    graphRagSpy.search.and.returnValue(of({
      answer: 'Alice leads Project Orion.',
      durationMs: 42,
      entities: [{ id: 'n1', name: 'Alice', type: 'PERSON' }],
      relationships: [{ source: 'Alice', type: 'LEADS', target: 'Project Orion' }]
    }));

    const kbSpy = jasmine.createSpyObj<KbGroundingService>('KbGroundingService', ['verify', 'explain']);
    kbSpy.verify.and.returnValue(of({
      verdict: 'SUPPORTED',
      confidence: 0.91,
      calibratedConfidence: 0.91,
      strengthBand: 'ESTABLISHED',
      evidenceAtoms: ['leads(Alice, ProjectOrion)'],
      activatedRules: ['rule_lead'],
      derivationDepth: 1,
      sourceProvenance: [],
      meta: { factSheetId: 7, asOf: '', stale: false, stalenessBudgetMs: 0, kbVersion: 1 }
    }));

    const routerSpy = jasmine.createSpyObj<Router>('Router', ['navigate']);
    const activeFs$ = new BehaviorSubject<any>({ id: 7, name: 'Default' });

    TestBed.configureTestingModule({
      imports: [GraphQaPanelComponent, NoopAnimationsModule],
      providers: [
        { provide: GraphRagService, useValue: graphRagSpy },
        { provide: KbGroundingService, useValue: kbSpy },
        { provide: FactSheetService, useValue: {
          activeSheet$: activeFs$.asObservable(),
          sheets$: of([{ id: 7, name: 'Default' }]),
          loadSheets: () => of([{ id: 7, name: 'Default' }])
        } },
        { provide: Router, useValue: routerSpy },
        { provide: ActivatedRoute, useValue: { queryParamMap: of(convertToParamMap({})) } },
        // GraphCatalogService -> GraphService need an HttpClient; catalog requests stay pending.
        provideHttpClient(),
        provideHttpClientTesting()
      ]
    });

    const fixture = TestBed.createComponent(GraphQaPanelComponent);
    const comp = fixture.componentInstance;
    fixture.detectChanges();

    comp.question = 'Who leads Project Orion?';
    comp.searchType = 'HYBRID';
    comp.askQuestion();
    fixture.detectChanges();

    expect(graphRagSpy.search).toHaveBeenCalledWith({
      query: 'Who leads Project Orion?',
      searchType: 'HYBRID',
      maxResults: 8,
      factSheetId: 7
    });
    expect(comp.qaResult?.answer).toBe('Alice leads Project Orion.');
    expect(fixture.nativeElement.textContent).toContain('Alice leads Project Orion.');

    comp.inspectEntity({ id: 'n1', name: 'Alice', type: 'PERSON' });
    expect(routerSpy.navigate).toHaveBeenCalledWith(['/explore'], { queryParams: { focusNode: 'n1' } });

    comp.claimAtom = 'leads(Alice, ProjectOrion)';
    comp.verifyClaim();
    expect(kbSpy.verify).toHaveBeenCalledWith({ atom: 'leads(Alice, ProjectOrion)', factSheetId: 7 });
    expect(comp.verifyResult?.verdict).toBe('SUPPORTED');
  });
});
