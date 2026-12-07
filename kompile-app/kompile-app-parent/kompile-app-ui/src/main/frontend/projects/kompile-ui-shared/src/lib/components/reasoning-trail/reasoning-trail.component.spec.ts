/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */

import { ComponentFixture, TestBed } from '@angular/core/testing';
import { SimpleChange } from '@angular/core';
import { NoopAnimationsModule } from '@angular/platform-browser/animations';

import { ReasoningTrailComponent } from './reasoning-trail.component';
import { ReasoningTrailDto } from '../../services/kb-grounding.service';

describe('ReasoningTrailComponent', () => {
  let fixture: ComponentFixture<ReasoningTrailComponent>;
  let component: ReasoningTrailComponent;

  const sampleTrail: ReasoningTrailDto = {
    targetId: 'worksFor(alice, acme)',
    question: 'Does Alice work for Acme?',
    confidence: 0.87,
    inferenceMode: 'HYBRID',
    naturalLanguageSummary: 'Alice works for Acme based on employment records.',
    breakdown: {
      pslScore: 0.72,
      mebnScore: 0.85,
      embeddingScore: 0.64
    },
    derivationTree: {
      atom: 'worksFor(alice, acme)',
      confidence: 0.87,
      rule: 'cax-sco / employment_rule',
      children: [
        { atom: 'memberOf(alice, eng)', confidence: 0.95, source: 'hr-doc.pdf' }
      ]
    },
    entailments: [
      {
        groundedRvOrAtomKey: 'IsEmployee(alice)',
        posterior: 0.91,
        activatedRules: ['prp-dom(MANAGES)', 'cax-sco(Employee -> Person)'],
        supportingFindingKeys: ['MANAGES(alice, bob)'],
        nearMissRules: ['cls-maxc1(missing manager cap)']
      }
    ],
    activatedRules: ['1.0: manages(?X, ?Y) -> employee(?X)'],
    traceGaps: [
      { question: 'Is Acme a subsidiary?', reason: 'No parent company relation observed' }
    ]
  };

  beforeEach(async () => {
    await TestBed.configureTestingModule({
      imports: [ReasoningTrailComponent, NoopAnimationsModule]
    }).compileComponents();

    fixture = TestBed.createComponent(ReasoningTrailComponent);
    component = fixture.componentInstance;
  });

  it('renders entailment decisions from Java EntailmentRecord wire fields and visible rule pills', () => {
    component.mode = 'full';
    component.trail = sampleTrail;
    component.ngOnChanges({ trail: new SimpleChange(null, sampleTrail, true) });
    fixture.detectChanges();

    const text = (fixture.nativeElement as HTMLElement).textContent || '';
    expect(text).toContain('Entailment Decisions (1)');
    expect(text).toContain('IsEmployee(alice)');
    expect(text).toContain('91%');
    expect(text).toContain('prp-dom(MANAGES)');
    expect(text).toContain('MANAGES(alice, bob)');
    expect(text).toContain('Almost fired:');
    expect(text).toContain('cls-maxc1(missing manager cap)');
    expect(text).toContain('cax-sco / employment_rule');
    expect(text).toContain('Is Acme a subsidiary?');
    expect(text).toContain('No parent company relation observed');
  });

  it('allows expanding compact trails inline to reveal breakdown, rules, and trace gaps', () => {
    component.mode = 'compact';
    component.trail = sampleTrail;
    component.ngOnChanges({ trail: new SimpleChange(null, sampleTrail, true) });
    fixture.detectChanges();

    expect(component.hasExpandableDetails).toBeTrue();
    expect(component.effectiveMode).toBe('compact');
    expect((fixture.nativeElement as HTMLElement).textContent).not.toContain('Open Questions / Trace Gaps');

    component.expandedFull = true;
    fixture.detectChanges();

    const text = (fixture.nativeElement as HTMLElement).textContent || '';
    expect(component.effectiveMode).toBe('full');
    expect(text).toContain('Signal breakdown');
    expect(text).toContain('Activated Rules (1)');
    expect(text).toContain('Open Questions / Trace Gaps');
  });

  it('precomputes breakdown segments on ngOnChanges without re-allocating on reads', () => {
    component.trail = sampleTrail;
    component.ngOnChanges({ trail: new SimpleChange(null, sampleTrail, true) });

    const firstRef = component.computedBreakdownSegments;
    expect(firstRef.length).toBe(3);
    expect(component.computedBreakdownSegments).toBe(firstRef);
  });

  it('renders Contextual Intelligence workspace deep-link and FUSED mode label when configured', () => {
    component.trail = { ...sampleTrail, inferenceMode: 'FUSED' };
    component.contextualIntelligenceUrl = 'http://localhost:8083/';
    component.ngOnChanges({ trail: new SimpleChange(null, component.trail, true) });
    fixture.detectChanges();

    const el = fixture.nativeElement as HTMLElement;
    expect(el.textContent || '').toContain('Multi-modal fused reasoning');
    const link = el.querySelector('a.ci-workspace-link') as HTMLAnchorElement | null;
    expect(link).not.toBeNull();
    expect(link?.getAttribute('href')).toBe('http://localhost:8083/#/graph');
  });
});
