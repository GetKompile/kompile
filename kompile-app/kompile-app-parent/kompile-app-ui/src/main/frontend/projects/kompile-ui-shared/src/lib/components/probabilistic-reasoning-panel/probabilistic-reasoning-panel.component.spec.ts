/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */

import { ComponentFixture, TestBed } from '@angular/core/testing';
import { NoopAnimationsModule } from '@angular/platform-browser/animations';
import { of } from 'rxjs';
import { ProbabilisticReasoningPanelComponent } from './probabilistic-reasoning-panel.component';
import { BayesianService, MTheoryStructure } from '../../services/bayesian.service';
import { PslInferenceResult, PslService } from '../../services/psl.service';
import { BayesianInferenceResult } from '../../models/attribution-models';

describe('ProbabilisticReasoningPanelComponent', () => {
  let fixture: ComponentFixture<ProbabilisticReasoningPanelComponent>;
  let component: ProbabilisticReasoningPanelComponent;
  let bayesianSpy: jasmine.SpyObj<BayesianService>;
  let pslSpy: jasmine.SpyObj<PslService>;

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
    bayesianSpy = jasmine.createSpyObj<BayesianService>('BayesianService', ['mebnTheory', 'queryMebn', 'queryMebnByType']);
    pslSpy = jasmine.createSpyObj<PslService>('PslService', ['infer', 'inferWithRules', 'stats']);
    bayesianSpy.mebnTheory.and.returnValue(of(mockTheory));
    bayesianSpy.queryMebn.and.returnValue(of(mockMebnResult));
    bayesianSpy.queryMebnByType.and.returnValue(of(mockMebnResult));
    pslSpy.infer.and.returnValue(of(mockPslResult));
    pslSpy.inferWithRules.and.returnValue(of(mockPslResult));
    pslSpy.stats.and.returnValue(of({ groundRules: 18, targetAtoms: 6 }));

    await TestBed.configureTestingModule({
      imports: [ProbabilisticReasoningPanelComponent, NoopAnimationsModule],
      providers: [
        { provide: BayesianService, useValue: bayesianSpy },
        { provide: PslService, useValue: pslSpy }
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
});
