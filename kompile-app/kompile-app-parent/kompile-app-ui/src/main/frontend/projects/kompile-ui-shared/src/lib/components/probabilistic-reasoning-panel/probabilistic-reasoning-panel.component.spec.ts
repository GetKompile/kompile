/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */

import { ComponentFixture, TestBed, fakeAsync, tick } from '@angular/core/testing';
import { NoopAnimationsModule } from '@angular/platform-browser/animations';
import { of } from 'rxjs';
import { ProbabilisticReasoningPanelComponent } from './probabilistic-reasoning-panel.component';
import { BayesianService, MTheoryStructure } from '../../services/bayesian.service';
import { PslInferenceResult, PslService } from '../../services/psl.service';
import { KbGroundingService } from '../../services/kb-grounding.service';
import { BayesianInferenceResult } from '../../models/attribution-models';
import { provideHttpClient } from '@angular/common/http';
import { provideHttpClientTesting } from '@angular/common/http/testing';

describe('ProbabilisticReasoningPanelComponent', () => {
  let fixture: ComponentFixture<ProbabilisticReasoningPanelComponent>;
  let component: ProbabilisticReasoningPanelComponent;
  let bayesianSpy: jasmine.SpyObj<BayesianService>;
  let pslSpy: jasmine.SpyObj<PslService>;
  let kbSpy: jasmine.SpyObj<KbGroundingService>;

  const mockTheory: MTheoryStructure = {
    name: 'SupplyChainMTheory',
    fragments: [
      {
        name: 'SupplierRiskMFrag',
        residentNodes: [{ name: 'AtRisk(s)', signature: '(Supplier)', states: ['false', 'true'], role: 'RESIDENT' }],
        inputNodes: [{ name: 'Delayed(o)', signature: '(Order)', states: ['false', 'true'], role: 'INPUT' }],
        contexts: ['supplies(s, o)'],
        edges: [{ parent: 'Delayed(o)', child: 'AtRisk(s)', strength: 0.78 }]
      }
    ]
  };

  const mockMebnResult: BayesianInferenceResult = {
    posteriors: { 'AtRisk(acme)': 0.84 },
    priors: { 'AtRisk(acme)': 0.30 },
    evidence: {},
    networkStats: {},
    variableToNodeId: { 'AtRisk(acme)': 'node-acme' },
    variableToTitle: { 'AtRisk(acme)': 'Acme Corp' },
    variableToMebnMeta: {
      'AtRisk(acme)': { mfragName: 'SupplierRiskMFrag', nodeRole: 'RESIDENT', rvName: 'AtRisk', entityType: 'Supplier' }
    },
    inferenceTrace: [],
    computedAt: '2026-12-07T00:00:00Z',
    computationTimeMs: 14
  };

  const mockPslResult: PslInferenceResult = {
    inferredTruth: { 'State(node-acme)': 0.91, 'State(node-beta)': 0.42 },
    observedTruth: { 'State(node-acme)': 0.95 },
    priors: { 'State(node-acme)': 0.5, 'State(node-beta)': 0.25 },
    atomToNodeId: { 'State(node-acme)': 'node-acme', 'State(node-beta)': 'node-beta' },
    atomToTitle: { 'State(node-acme)': 'Acme Corp', 'State(node-beta)': 'Beta Ltd' },
    rules: ['1.0: State(X) & Link(X, Y) -> State(Y)'],
    topViolations: ['0.09: State(node-acme) & Link(node-acme, node-beta) -> State(node-beta)'],
    stats: { converged: true, iterations: 42 },
    computationTimeMs: 9
  };

  beforeEach(async () => {
    bayesianSpy = jasmine.createSpyObj<BayesianService>('BayesianService', [
      'mebnTheory', 'queryMebn', 'queryMebnByType', 'quickSensitivity', 'mostProbableExplanation'
    ]);
    pslSpy = jasmine.createSpyObj<PslService>('PslService', ['infer', 'inferWithRules', 'stats']);
    kbSpy = jasmine.createSpyObj<KbGroundingService>('KbGroundingService', [
      'unifiedExplain', 'explainFused', 'exportExplainProv', 'getLearnedRuleWeights', 'getLearnedCausalWeights',
      'listPredicates'
    ]);
    // GraphCatalogService.load (entity chips) asks the KB for predicates on init.
    kbSpy.listPredicates.and.returnValue(of({ predicates: [] }));
    bayesianSpy.mebnTheory.and.returnValue(of(mockTheory));
    bayesianSpy.queryMebn.and.returnValue(of(mockMebnResult));
    bayesianSpy.queryMebnByType.and.returnValue(of(mockMebnResult));
    bayesianSpy.quickSensitivity.and.returnValue(of({
      sensitivities: { 'node-beta': 0.32 },
      priors: { 'node-beta': 0.5 },
      baselinePosterior: 0.84,
      queryPrior: 0.30,
      queryNodeId: 'node-acme',
      computationTimeMs: 5
    }));
    bayesianSpy.mostProbableExplanation.and.returnValue(of({
      assignments: { 'node-acme': 1, 'node-beta': 0 },
      posteriors: { 'AtRisk(acme)': 0.84, 'AtRisk(beta)': 0.22 },
      priors: { 'AtRisk(acme)': 0.30, 'AtRisk(beta)': 0.40 },
      evidence: {},
      inferenceTrace: [],
      variableToNodeId: { 'AtRisk(acme)': 'node-acme', 'AtRisk(beta)': 'node-beta' },
      variableToTitle: { 'AtRisk(acme)': 'Acme Corp', 'AtRisk(beta)': 'Beta Ltd' },
      networkStats: {},
      computedAt: '2026-12-09T00:00:00Z',
      computationTimeMs: 8
    }));
    kbSpy.getLearnedRuleWeights.and.returnValue(of({
      programId: 'default', version: 2, weights: { 'causal_prop': 1.25 }, availablePrograms: ['default']
    }));
    kbSpy.getLearnedCausalWeights.and.returnValue(of([
      { mFragName: 'SupplierRiskMFrag', conditionDescription: 'Delayed->AtRisk', learnedStrength: 0.82 }
    ]));
    kbSpy.unifiedExplain.and.returnValue(of({
      targetId: 'node-acme', inferenceMode: 'MEBN', confidence: 0.84, naturalLanguageSummary: 'Supported by causal link.'
    }));
    kbSpy.explainFused.and.returnValue(of({
      targetId: 'node-acme', fusedConfidence: 0.86, modalityCount: 3, activeModalityCount: 2,
      trail: { modalities: [{ modality: 'MEBN', confidence: 0.84, summary: 'Causal support' }] },
      traceGaps: []
    }));
    pslSpy.infer.and.returnValue(of(mockPslResult));
    pslSpy.inferWithRules.and.returnValue(of(mockPslResult));
    pslSpy.stats.and.returnValue(of({ groundRules: 18, targetAtoms: 6 }));

    await TestBed.configureTestingModule({
      imports: [ProbabilisticReasoningPanelComponent, NoopAnimationsModule],
      providers: [
        { provide: BayesianService, useValue: bayesianSpy },
        { provide: PslService, useValue: pslSpy },
        { provide: KbGroundingService, useValue: kbSpy },
        // GraphCatalogService -> GraphService (injected by the component) need an HttpClient.
        provideHttpClient(),
        provideHttpClientTesting()
      ]
    }).compileComponents();

    fixture = TestBed.createComponent(ProbabilisticReasoningPanelComponent);
    component = fixture.componentInstance;
    fixture.detectChanges();
  });

  it('loads MTheory fragments on init and runs MEBN query by entity type', () => {
    expect(bayesianSpy.mebnTheory).toHaveBeenCalled();
    expect(component.mebnTheory?.fragments.length).toBe(1);

    component.mebnEntityType = 'Supplier';
    component.runMebnQuery();
    expect(bayesianSpy.queryMebnByType).toHaveBeenCalled();
    expect(component.mebnRows.length).toBe(1);
    expect(component.mebnRows[0].label).toBe('Acme Corp');
    expect(component.mebnRows[0].meta?.mfragName).toBe('SupplierRiskMFrag');
  });

  it('runs default PSL inference and custom PSL rules with evidence parsing', () => {
    component.pslEvidenceInput = 'node-acme=0.95';
    component.runPslInference();
    expect(pslSpy.infer).toHaveBeenCalledWith(jasmine.objectContaining({
      evidence: { 'node-acme': 0.95 }
    }));
    expect(component.pslRows.length).toBe(2);
    expect(component.pslRows[0].label).toBe('Acme Corp');
    expect(component.pslRows[0].observed).toBeTrue();

    component.pslRulesInput = '1.0: State(X) & Link(X, Y) -> State(Y)';
    component.runPslInference();
    expect(pslSpy.inferWithRules).toHaveBeenCalledWith(jasmine.objectContaining({
      rules: ['1.0: State(X) & Link(X, Y) -> State(Y)']
    }));
  });

  it('pins MEBN What-If evidence, inspects causal drivers, and extracts typed fragment signatures', () => {
    expect(component.fragmentTypeSignatures(mockTheory.fragments[0])).toEqual(['Supplier', 'Order']);

    component.factSheetId = 4;
    component.pinMebnEvidence('AtRisk(acme)', 'Acme Corp', 1, true);

    expect(bayesianSpy.queryMebn).toHaveBeenCalledWith(jasmine.objectContaining({
      evidence: { 'AtRisk(acme)': 1 },
      factSheetId: 4
    }));
    expect(component.mebnEvidenceItems.length).toBe(1);

    component.inspectDrivers(component.mebnRows[0]);
    expect(bayesianSpy.quickSensitivity).toHaveBeenCalledWith('node-acme', 3, 60);
    expect(component.sensitivityDrivers.length).toBe(1);
    expect(component.sensitivityDrivers[0].impact).toBeCloseTo(0.32, 3);
  });

  it('classifies PSL soft-truth bands and supports slider/row fuzzy evidence updates', () => {
    component.pinPslRowAndRerun('node-beta', 'Beta Ltd', 0.85);
    expect(pslSpy.infer).toHaveBeenCalledWith(jasmine.objectContaining({
      evidence: { 'node-beta': 0.85 }
    }));
    expect(component.pslEvidenceItems.length).toBe(1);
    expect(component.pslRows[0].band).toBe('High');
    expect(component.pslRows[1].band).toBe('Uncertain');
  });

  it('solves Most Likely Global Scenario (MPE) and opens single + fused integrated reasoning trace', () => {
    component.runMostLikelyScenario();
    expect(bayesianSpy.mostProbableExplanation).toHaveBeenCalled();
    expect(component.scenarioRows.length).toBe(2);
    expect(component.scenarioRows[0].assignedTrue).toBeTrue();

    component.openTrace('node-acme', 'Acme Corp', 'MEBN');
    expect(kbSpy.unifiedExplain).toHaveBeenCalledWith(jasmine.objectContaining({
      target: 'node-acme',
      mode: 'MEBN'
    }));

    component.switchTraceView('fused');
    expect(kbSpy.explainFused).toHaveBeenCalledWith(jasmine.objectContaining({
      target: 'node-acme'
    }));
    expect(component.fusedTraceResponse?.fusedConfidence).toBeCloseTo(0.86, 2);
  });

  it('resolves human-readable entity chips and automatically applies type/scope filters', fakeAsync(() => {
    component.catalog = {
      factSheetId: 0,
      nodes: [
        { nodeId: 'node-acme', title: 'Acme Corp', nodeType: 'Supplier', edgeCount: 5 } as any,
        { nodeId: 'node-ord', title: 'Order 42', nodeType: 'Order', edgeCount: 2 } as any
      ],
      totalNodes: 2,
      totalEdges: 7,
      entityTypes: [{ type: 'Supplier', count: 1 }, { type: 'Order', count: 1 }],
      relationTypes: []
    } as any;
    component.mebnSeedInput = 'node-acme';
    component.rebuildSeedChips();
    component.rebuildFilteredNodes();

    expect(component.showRawIds).toBeFalse();
    expect(component.autoApplyFilters).toBeTrue();
    expect(component.mebnSelectedSeedChips).toEqual([
      { nodeId: 'node-acme', label: 'Acme Corp', type: 'Supplier' }
    ]);

    bayesianSpy.queryMebnByType.calls.reset();
    component.selectMebnEntityType('Supplier');
    expect(component.filteredCatalogNodes.map(n => n.nodeId)).toEqual(['node-acme']);
    expect(bayesianSpy.queryMebnByType).toHaveBeenCalledWith(jasmine.objectContaining({
      entityType: 'Supplier'
    }));

    bayesianSpy.queryMebnByType.calls.reset();
    component.maxDepth = 4;
    component.onScopeParamsChanged();
    tick(300);
    expect(bayesianSpy.queryMebnByType).toHaveBeenCalledWith(jasmine.objectContaining({
      maxDepth: 4
    }));
  }));
});
