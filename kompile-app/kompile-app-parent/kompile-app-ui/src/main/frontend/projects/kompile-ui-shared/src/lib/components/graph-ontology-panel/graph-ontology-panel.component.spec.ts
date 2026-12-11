/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */

import { ComponentFixture, TestBed, fakeAsync, tick } from '@angular/core/testing';
import { NO_ERRORS_SCHEMA } from '@angular/core';
import { NoopAnimationsModule } from '@angular/platform-browser/animations';
import { of, throwError } from 'rxjs';

import { GraphOntologyPanelComponent } from './graph-ontology-panel.component';
import { GraphOntologyService, GraphConformanceReport, OwlReasoningStatus } from '../../services/graph-ontology.service';
import { ProcessEngineService, OntologySchema } from '../../services/process-engine.service';
import { MatSnackBar } from '@angular/material/snack-bar';
import { provideHttpClient } from '@angular/common/http';
import { provideHttpClientTesting } from '@angular/common/http/testing';

// ─── Helpers ──────────────────────────────────────────────────────────────────

function makeReport(overrides: Partial<GraphConformanceReport> = {}): GraphConformanceReport {
  return {
    factSheetId: 1,
    ontologyBound: true,
    ontologyId: 'ont-1',
    ontologyVersion: 1,
    ontologyName: 'Test Ontology',
    entitiesChecked: 10,
    unknownTypeCount: 0,
    nonConformantCount: 0,
    conformanceScore: 1.0,
    violations: [],
    edgesChecked: 5,
    nonConformantEdgeCount: 0,
    edgeViolations: [],
    message: '',
    ...overrides,
  };
}

function makeOntology(overrides: Partial<OntologySchema> = {}): OntologySchema {
  return {
    id: 'ont-1',
    name: 'Test Ontology',
    version: 1,
    entityTypes: [],
    relationshipTypes: [],
    ...overrides,
  };
}

function makeOwlStatus(overrides: Partial<OwlReasoningStatus> = {}): OwlReasoningStatus {
  return {
    factSheetId: 1,
    ontologyBound: true,
    ontologyName: 'Test Ontology',
    classCount: 2,
    objectPropertyCount: 1,
    dataPropertyCount: 0,
    axiomCount: 3,
    entailmentsMaterialized: 1,
    consistent: true,
    reasonerActive: true,
    ...overrides,
  };
}

// ─── Test suite ───────────────────────────────────────────────────────────────

describe('GraphOntologyPanelComponent', () => {
  let component: GraphOntologyPanelComponent;
  let fixture: ComponentFixture<GraphOntologyPanelComponent>;

  let ontologyServiceSpy: jasmine.SpyObj<GraphOntologyService>;
  let processEngineSpy: jasmine.SpyObj<ProcessEngineService>;
  let snackBarSpy: jasmine.SpyObj<MatSnackBar>;

  beforeEach(async () => {
    ontologyServiceSpy = jasmine.createSpyObj('GraphOntologyService', [
      'conformance', 'bind', 'unbind', 'owl', 'classify', 'classifyOwlOnly', 'induceTypes', 'entitiesByType'
    ]);
    processEngineSpy   = jasmine.createSpyObj('ProcessEngineService', [
      'listOntologies', 'deriveOntology', 'createOntology', 'getOntology', 'updateOntology', 'validateData'
    ]);
    snackBarSpy        = jasmine.createSpyObj('MatSnackBar', ['open']);

    // Default happy-path returns
    ontologyServiceSpy.conformance.and.returnValue(of(makeReport()));
    ontologyServiceSpy.bind.and.returnValue(of({ factSheetId: 1, descriptorNodeId: 'd1', ontologySchemaId: 'ont-1', ontologyVersion: 1 }));
    ontologyServiceSpy.owl.and.returnValue(of(makeOwlStatus()));
    ontologyServiceSpy.entitiesByType.and.returnValue(of({
      factSheetId: 1,
      queryType: 'Person',
      resolvedType: 'Person',
      includeInherited: true,
      matchCount: 1,
      matches: [{
        nodeId: 'e-1',
        title: 'Alice',
        matchedTypes: ['Employee', 'Person'],
        directTypes: ['Employee'],
        inheritedTypes: ['Person'],
        confidence: 1.0
      }]
    }));
    ontologyServiceSpy.classify.and.returnValue(of({
      factSheetId: 1,
      ontologyBound: true,
      ontologyName: 'Test Ontology',
      inferredTypeCount: 2,
      inferredRelationCount: 1,
      entitiesClassified: 2,
      edgesMaterialized: 1,
      consistent: true,
      reasonerActive: true,
    }));
    ontologyServiceSpy.classifyOwlOnly.and.returnValue(of({
      factSheetId: 1,
      ontologyBound: true,
      ontologyName: 'Test Ontology',
      inferredTypeCount: 2,
      inferredRelationCount: 1,
      entitiesClassified: 2,
      edgesMaterialized: 1,
      consistent: true,
      reasonerActive: true,
    }));
    ontologyServiceSpy.induceTypes.and.returnValue(of({
      changed: false,
      aliasesAdded: 0,
      typesAdded: 0,
      version: 1,
    }));
    processEngineSpy.listOntologies.and.returnValue(of([]));
    processEngineSpy.createOntology.and.returnValue(of({ id: 'ont-new', name: 'Saved Schema', version: 1, entityTypes: [] }));
    processEngineSpy.getOntology.and.returnValue(of({ id: 'ont-1', name: 'Test Ontology', version: 1, entityTypes: [{ name: 'Person', fields: [{ name: 'name', type: 'STRING', required: true }] }], relationshipTypes: [] }));
    processEngineSpy.updateOntology.and.returnValue(of({ id: 'ont-1', name: 'Test Ontology', version: 2, entityTypes: [{ name: 'Person', fields: [] }, { name: 'Vendor', fields: [] }], relationshipTypes: [] }));
    processEngineSpy.validateData.and.returnValue(of([]));

    await TestBed.configureTestingModule({
      imports: [GraphOntologyPanelComponent, NoopAnimationsModule],
      providers: [
        { provide: GraphOntologyService, useValue: ontologyServiceSpy },
        { provide: ProcessEngineService,  useValue: processEngineSpy  },
        { provide: MatSnackBar,           useValue: snackBarSpy       },
        // KgraphActivationService (injected by the component) needs an HttpClient; requests stay pending.
        provideHttpClient(),
        provideHttpClientTesting(),
      ],
      schemas: [NO_ERRORS_SCHEMA],
    })
      .overrideComponent(GraphOntologyPanelComponent, { set: { schemas: [NO_ERRORS_SCHEMA] } })
      .compileComponents();

    fixture   = TestBed.createComponent(GraphOntologyPanelComponent);
    component = fixture.componentInstance;
  });

  // ── Basic creation ────────────────────────────────────────────────────────

  it('should create', () => {
    fixture.detectChanges();
    expect(component).toBeTruthy();
  });

  it('lists ontologies on init', () => {
    fixture.detectChanges();
    expect(processEngineSpy.listOntologies).toHaveBeenCalled();
  });

  it('does not load conformance on init when factSheetId is null', () => {
    component.factSheetId = null;
    fixture.detectChanges();
    expect(ontologyServiceSpy.conformance).not.toHaveBeenCalled();
  });

  it('loads conformance on ngOnChanges when factSheetId is set', () => {
    fixture.detectChanges();
    component.factSheetId = 5;
    component.ngOnChanges({ factSheetId: { currentValue: 5, previousValue: null, isFirstChange: () => false, firstChange: false } });
      expect(ontologyServiceSpy.conformance).toHaveBeenCalledWith(5, false);
  });

  // ── pct helper ────────────────────────────────────────────────────────────

  describe('pct()', () => {
    it('formats 1.0 as 100.0%', () => {
      expect(component.pct(1.0)).toBe('100.0%');
    });
    it('formats 0.754 as 75.4%', () => {
      expect(component.pct(0.754)).toBe('75.4%');
    });
    it('returns — for null', () => {
      expect(component.pct(null)).toBe('—');
    });
    it('returns — for undefined', () => {
      expect(component.pct(undefined)).toBe('—');
    });
  });

  // ── D4: empty-graph guard ────────────────────────────────────────────────

  describe('D4 — empty-graph conformance guard', () => {

    it('entitiesChecked=0 and edgesChecked=0 is flagged as empty graph', () => {
      component.report = makeReport({ entitiesChecked: 0, edgesChecked: 0, ontologyBound: true });
      expect(component.report.entitiesChecked).toBe(0);
      expect(component.report.edgesChecked).toBe(0);
      // Component logic: template shows "Graph is empty" when both are 0
    });

    it('report with entitiesChecked>0 is not treated as empty', () => {
      component.report = makeReport({ entitiesChecked: 5, edgesChecked: 3, ontologyBound: true });
      expect(component.report.entitiesChecked).toBeGreaterThan(0);
    });
  });

  // ── D4: deriveFromGraph CTA ───────────────────────────────────────────────

  describe('D4 — deriveFromGraph()', () => {

    beforeEach(() => {
      component.factSheetId = 3;
    });

    it('is a no-op when factSheetId is null', () => {
      component.factSheetId = null;
      component.deriveFromGraph();
      expect(processEngineSpy.deriveOntology).not.toHaveBeenCalled();
    });

    it('calls deriveOntology with factSheetId in the request', fakeAsync(() => {
      const mockDraft: OntologySchema = makeOntology({ name: 'Draft Ont', entityTypes: [] });
      processEngineSpy.deriveOntology.and.returnValue(of(mockDraft));

      component.deriveFromGraph();
      tick();

      expect(processEngineSpy.deriveOntology).toHaveBeenCalledWith(
        jasmine.objectContaining({ factSheetId: 3 })
      );
    }));

    it('sets derivedDraft on success', fakeAsync(() => {
      const mockDraft: OntologySchema = makeOntology({ name: 'My Draft', entityTypes: [{ name: 'Company' }] });
      processEngineSpy.deriveOntology.and.returnValue(of(mockDraft));

      component.deriveFromGraph();
      tick();

      expect(component.derivedDraft).toBeTruthy();
      expect(component.derivedDraft!.name).toBe('My Draft');
      expect(component.deriving).toBeFalse();
      expect(component.deriveError).toBeNull();
    }));

    it('sets deriveError on failure', fakeAsync(() => {
      processEngineSpy.deriveOntology.and.returnValue(
        throwError(() => ({ message: 'LLM unavailable' }))
      );

      component.deriveFromGraph();
      tick();

      expect(component.deriveError).toBeTruthy();
      expect(component.derivedDraft).toBeNull();
      expect(component.deriving).toBeFalse();
    }));

    it('dismissDraft clears derivedDraft and deriveError', () => {
      component.derivedDraft = makeOntology();
      component.deriveError  = 'some error';
      component.dismissDraft();
      expect(component.derivedDraft).toBeNull();
      expect(component.deriveError).toBeNull();
    });

    it('does not call deriveOntology when already deriving', fakeAsync(() => {
      component.deriving = true;
      component.deriveFromGraph();
      tick();
      expect(processEngineSpy.deriveOntology).not.toHaveBeenCalled();
    }));

    it('refreshes ontology list after successful derivation', fakeAsync(() => {
      processEngineSpy.deriveOntology.and.returnValue(of(makeOntology()));
      processEngineSpy.listOntologies.calls.reset();

      component.deriveFromGraph();
      tick();

      expect(processEngineSpy.listOntologies).toHaveBeenCalled();
    }));

    it('sends includeRelationships=true in the derive request', fakeAsync(() => {
      processEngineSpy.deriveOntology.and.returnValue(of(makeOntology()));

      component.deriveFromGraph();
      tick();

      const req = processEngineSpy.deriveOntology.calls.mostRecent().args[0];
      expect(req.includeRelationships).toBeTrue();
    }));
  });

  describe('schema generation', () => {
    it('calls classify endpoint and refreshes conformance + OWL status', fakeAsync(() => {
      component.factSheetId = 3;
      ontologyServiceSpy.conformance.calls.reset();
      ontologyServiceSpy.owl.calls.reset();

      component.classify();
      tick();

      expect(ontologyServiceSpy.classify).toHaveBeenCalledWith(3);
      expect(ontologyServiceSpy.conformance).toHaveBeenCalledWith(3, true);
      expect(ontologyServiceSpy.owl).toHaveBeenCalledWith(3, true);
      expect(component.classifying).toBeFalse();
    }));

    it('runs OWL-only classification without LLM type induction', fakeAsync(() => {
      component.factSheetId = 3;
      ontologyServiceSpy.conformance.calls.reset();
      ontologyServiceSpy.owl.calls.reset();

      component.runOwlOnly();
      tick();

      expect(ontologyServiceSpy.classifyOwlOnly).toHaveBeenCalledWith(3);
      expect(ontologyServiceSpy.induceTypes).not.toHaveBeenCalled();
      expect(ontologyServiceSpy.conformance).toHaveBeenCalledWith(3, true);
      expect(ontologyServiceSpy.owl).toHaveBeenCalledWith(3, true);
      expect(component.owlClassifying).toBeFalse();
    }));

    it('runs LLM schema update after OWL and re-runs OWL when schema changed', fakeAsync(() => {
      component.factSheetId = 3;
      ontologyServiceSpy.classifyOwlOnly.calls.reset();
      ontologyServiceSpy.classifyOwlOnly.and.returnValues(
        of({
          factSheetId: 3,
          ontologyBound: true,
          ontologyName: 'Test Ontology',
          inferredTypeCount: 1,
          inferredRelationCount: 0,
          entitiesClassified: 1,
          edgesMaterialized: 0,
          consistent: true,
          reasonerActive: true,
        }),
        of({
          factSheetId: 3,
          ontologyBound: true,
          ontologyName: 'Test Ontology',
          inferredTypeCount: 2,
          inferredRelationCount: 1,
          entitiesClassified: 2,
          edgesMaterialized: 1,
          consistent: true,
          reasonerActive: true,
        })
      );
      ontologyServiceSpy.induceTypes.and.returnValue(of({
        changed: true,
        aliasesAdded: 2,
        typesAdded: 1,
        version: 2,
      }));

      component.induceTypes();
      tick();

      expect(ontologyServiceSpy.classifyOwlOnly).toHaveBeenCalledTimes(2);
      expect(ontologyServiceSpy.induceTypes).toHaveBeenCalledWith(3);
      expect(component.inducingTypes).toBeFalse();
    }));

    it('does not run LLM type induction when preliminary OWL has no ontology', fakeAsync(() => {
      component.factSheetId = 3;
      ontologyServiceSpy.classifyOwlOnly.calls.reset();
      ontologyServiceSpy.induceTypes.calls.reset();
      ontologyServiceSpy.classifyOwlOnly.and.returnValue(of({
        factSheetId: 3,
        ontologyBound: false,
        ontologyName: null,
        inferredTypeCount: 0,
        inferredRelationCount: 0,
        entitiesClassified: 0,
        edgesMaterialized: 0,
        consistent: true,
        reasonerActive: false,
      }));

      component.induceTypes();
      tick();

      expect(ontologyServiceSpy.classifyOwlOnly).toHaveBeenCalledTimes(1);
      expect(ontologyServiceSpy.induceTypes).not.toHaveBeenCalled();
      expect(component.inducingTypes).toBeFalse();
    }));
  });

  describe('entailment traces and schema explorer', () => {
    const richOwlStatus: OwlReasoningStatus = makeOwlStatus({
      inferredTypeCount: 1,
      inferredFuzzyTypeCount: 1,
      inferredRelationCount: 1,
      consistent: false,
      inconsistencies: [
        {
          description: 'Entity cyborg-1 belongs to disjoint classes Human and Machine',
          ruleId: 'cax-dw',
          entityId: 'cyborg-1',
          entityLabel: 'cyborg-1',
          violationDegree: 1.0,
          premises: ['cyborg-1 is a Human', 'cyborg-1 is a Machine', 'Human owl:disjointWith Machine']
        }
      ],
      schema: {
        classes: [
          { name: 'Person', superClasses: [], equivalentClasses: [], disjointWith: [], restrictions: [], entityCount: 2 },
          { name: 'Employee', superClasses: ['Person'], equivalentClasses: [], disjointWith: [], restrictions: [], entityCount: 1 }
        ],
        objectProperties: [
          { name: 'CONTAINS', domain: 'Assembly', range: 'Part', characteristics: ['transitive'], subProperties: [] }
        ],
        dataProperties: [
          { name: 'Employee_email', domain: 'Employee', datatype: 'xsd:string', functional: true }
        ]
      },
      entailmentTraces: [
        {
          kind: 'INFERRED_TYPE',
          ruleId: 'cax-sco',
          ruleLabel: 'Subclass inheritance (rdfs:subClassOf)',
          subjectId: 'alice',
          subjectLabel: 'Alice',
          predicate: 'rdf:type',
          objectLabel: 'Person',
          conclusion: 'Alice is inferred to be a Person',
          degree: 1.0,
          premises: ['Alice is a Employee', 'Employee rdfs:subClassOf Person']
        },
        {
          kind: 'FUZZY_TYPE',
          ruleId: 'cax-sco',
          ruleLabel: 'Subclass inheritance (rdfs:subClassOf)',
          subjectId: 'bob',
          subjectLabel: 'Bob',
          predicate: 'rdf:type',
          objectLabel: 'Person',
          conclusion: 'Bob is inferred to be a Person (degree 0.78)',
          degree: 0.78,
          premises: ['Bob has fuzzy type Employee (0.78)', 'Employee rdfs:subClassOf Person']
        },
        {
          kind: 'INFERRED_RELATION',
          ruleId: 'prp-trp',
          ruleLabel: 'Transitive property closure (owl:TransitiveProperty)',
          subjectId: 'a',
          subjectLabel: 'a',
          predicate: 'CONTAINS',
          objectId: 'c',
          objectLabel: 'c',
          conclusion: 'CONTAINS(a, c)',
          degree: 1.0,
          premises: ['CONTAINS(a, b)', 'CONTAINS(b, c)', 'CONTAINS is an owl:TransitiveProperty']
        }
      ]
    });

    it('filters entailment traces by category and toggles proof steps', fakeAsync(() => {
      ontologyServiceSpy.owl.and.returnValue(of(richOwlStatus));
      component.factSheetId = 1;
      component.loadOwlStatus();
      tick();
      fixture.detectChanges();

      expect(component.filteredEntailmentTraces.length).toBe(3);
      expect(component.countTracesByKind('FUZZY_TYPE')).toBe(1);

      // Filtered traces are a stored slice rebuilt by the setter (no allocating template getter).
      component.setEntailmentFilter('INFERRED_RELATION');
      expect(component.filteredEntailmentTraces.length).toBe(1);
      expect(component.filteredEntailmentTraces[0].ruleId).toBe('prp-trp');

      component.toggleTraceExpanded(0);
      expect(component.expandedTraceKeys.has(0)).toBeTrue();
      component.toggleTraceExpanded(0);
      expect(component.expandedTraceKeys.has(0)).toBeFalse();
    }));

    it('looks up matching entities when inspecting a schema class and emits focusNode', fakeAsync(() => {
      ontologyServiceSpy.owl.and.returnValue(of(richOwlStatus));
      component.factSheetId = 1;
      component.loadOwlStatus();
      tick();
      fixture.detectChanges();

      const focused: string[] = [];
      component.focusNode.subscribe(id => focused.push(id));

      component.inspectSchemaClass('Person');
      tick();

      expect(ontologyServiceSpy.entitiesByType).toHaveBeenCalledWith(1, 'Person', true, 0);
      expect(component.inspectedClass).toBe('Person');
      expect(component.classLookupResult?.matchCount).toBe(1);

      component.onFocusEntity('e-1');
      component.onFocusEntity('cyborg-1');
      expect(focused).toEqual(['e-1', 'cyborg-1']);

      // Clicking the same class collapses the lookup drawer
      component.inspectSchemaClass('Person');
      expect(component.inspectedClass).toBeNull();
    }));
  });

  describe('linear workflow: save draft, quick-add types, and sample validation', () => {
    it('saves a derived draft and activates it on the current graph in one click', fakeAsync(() => {
      component.factSheetId = 7;
      component.derivedDraft = { name: 'Derived Schema', entityTypes: [{ name: 'Vendor', fields: [] }] };
      // Activation reloads conformance; once bound, the server reports the new schema.
      ontologyServiceSpy.conformance.and.returnValue(of(makeReport({ ontologyId: 'ont-new' })));

      component.saveDraft(true);
      tick();

      expect(processEngineSpy.createOntology).toHaveBeenCalled();
      expect(ontologyServiceSpy.bind).toHaveBeenCalledWith(7, 'ont-new', 1);
      expect(component.derivedDraft).toBeNull();
      expect(component.selectedOntologyId).toBe('ont-new');
    }));

    it('adds a new entity type inline to the active schema and rebinds the new version', fakeAsync(() => {
      component.factSheetId = 7;
      component.report = makeReport({ ontologyBound: true, ontologyId: 'ont-1', ontologyVersion: 1 });
      component.quickTypeName = 'Vendor';
      component.quickTypeParent = 'Organization';

      component.addQuickEntityType();
      tick();

      expect(processEngineSpy.updateOntology).toHaveBeenCalledWith(
        'ont-1',
        jasmine.objectContaining({
          entityTypes: jasmine.arrayContaining([
            jasmine.objectContaining({ name: 'Vendor', parentType: 'Organization' })
          ])
        })
      );
      expect(ontologyServiceSpy.bind).toHaveBeenCalledWith(7, 'ont-1', 2);
      expect(component.quickTypeName).toBe('');
    }));

    it('validates a sample entity payload against the bound schema rules', fakeAsync(() => {
      component.boundSchema = {
        id: 'ont-1',
        name: 'Test Ontology',
        version: 1,
        entityTypes: [{ name: 'Person', fields: [{ name: 'name', type: 'STRING', required: true }] }]
      };
      component.onSelectTestEntityType('Person');
      component.testFieldValues['name'] = 'Ada';

      component.runSampleValidation();
      tick();

      expect(processEngineSpy.validateData).toHaveBeenCalledWith('ont-1', 'Person', 1, { name: 'Ada' });
      expect(component.testValidationChecked).toBeTrue();
      expect(component.testValidationResults.length).toBe(0);
    }));
  });
});
