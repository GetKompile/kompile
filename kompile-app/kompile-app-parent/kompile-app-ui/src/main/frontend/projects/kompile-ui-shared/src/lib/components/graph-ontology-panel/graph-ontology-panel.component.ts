/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

import { Component, EventEmitter, Input, OnChanges, OnDestroy, OnInit, Optional, Output, SimpleChanges } from '@angular/core';
import { CommonModule } from '@angular/common';
import { FormsModule } from '@angular/forms';
import { MatButtonModule } from '@angular/material/button';
import { MatIconModule } from '@angular/material/icon';
import { MatCardModule } from '@angular/material/card';
import { MatFormFieldModule } from '@angular/material/form-field';
import { MatInputModule } from '@angular/material/input';
import { MatSelectModule } from '@angular/material/select';
import { MatCheckboxModule } from '@angular/material/checkbox';
import { MatMenuModule } from '@angular/material/menu';
import { MatProgressSpinnerModule } from '@angular/material/progress-spinner';
import { MatTooltipModule } from '@angular/material/tooltip';
import { MatSnackBar, MatSnackBarModule } from '@angular/material/snack-bar';
import { MatDividerModule } from '@angular/material/divider';
import { MatExpansionModule } from '@angular/material/expansion';
import {
  GraphOntologyService,
  GraphConformanceReport,
  OntologyAnswerabilityReport,
  OntologyExportResult,
  OntologyReadinessReport,
  OwlReasoningStatus,
  OwlEntailmentDecision,
  OwlEntailmentKind,
  TypedEntityMatchResponse
} from '../../services/graph-ontology.service';
import {
  ProcessEngineService,
  OntologySchema,
  EntityTypeDefinition,
  MetricDefinition,
  RelationshipTypeDefinition,
  ValidationRule,
  DeriveOntologyRequest
} from '../../services/process-engine.service';
import { KgraphActivationService } from '../../services/kgraph-activation.service';
import { Subject, Subscription, of } from 'rxjs';
import { map, switchMap, takeUntil } from 'rxjs/operators';

/**
 * Step 1 of the Ontology workspace ("Setup & Verify"):
 * Choose or auto-derive a type schema, add entity/relationship types inline,
 * run plain-English type classification & consistency checks, and verify entity types
 * or sample records against schema rules.
 */
@Component({
  selector: 'app-graph-ontology-panel',
  standalone: true,
  imports: [
    CommonModule,
    FormsModule,
    MatButtonModule,
    MatIconModule,
    MatCardModule,
    MatFormFieldModule,
    MatInputModule,
    MatSelectModule,
    MatCheckboxModule,
    MatMenuModule,
    MatProgressSpinnerModule,
    MatTooltipModule,
    MatSnackBarModule,
    MatDividerModule,
    MatExpansionModule
  ],
  templateUrl: './graph-ontology-panel.component.html',
  styleUrls: ['./graph-ontology-panel.component.css']
})
export class GraphOntologyPanelComponent implements OnInit, OnChanges, OnDestroy {
  @Input() factSheetId: number | null = null;
  /** Bumped by parent when another tab modifies or activates a schema. */
  @Input() refreshToken = 0;
  /** Emits a nodeId when the user clicks an entity in a trace, conflict, violation, or type lookup. */
  @Output() focusNode = new EventEmitter<string>();
  /** Emits when the user wants to open the full Type Builder tab (optionally for a specific schema id). */
  @Output() openBuilder = new EventEmitter<string | null>();
  /** Emits whenever the active schema or its version changes so sibling tabs can refresh. */
  @Output() schemaChanged = new EventEmitter<void>();

  ontologies: OntologySchema[] = [];
  report: GraphConformanceReport | null = null;
  boundSchema: OntologySchema | null = null;
  selectedOntologyId: string | null = null;

  loading = false;
  binding = false;
  conformanceError: string | null = null;

  // Type check & inference status (backed by /api/graph-ontology/owl)
  owlStatus: OwlReasoningStatus | null = null;
  owlLoading = false;
  owlError: string | null = null;
  classifying = false;
  owlClassifying = false;
  inducingTypes = false;
  showTechnicalDetails = false;

  // Inferred decision traces (stored slices — never allocate in template getters)
  entailmentFilter: 'ALL' | OwlEntailmentKind = 'ALL';
  filteredEntailmentTraces: OwlEntailmentDecision[] = [];
  traceCounts: Record<OwlEntailmentKind, number> = {
    INFERRED_TYPE: 0,
    FUZZY_TYPE: 0,
    INFERRED_RELATION: 0,
    INCONSISTENCY: 0
  };
  sampleEntailmentRows: { raw: string; prose: string }[] = [];
  expandedTraceKeys = new Set<number>();

  // Stored type list for quick-add dropdowns & type verifier (no template getter allocations)
  availableTypeNames: string[] = [];

  // Step 2: Inline quick-add type / relationship state
  quickAddMode: 'type' | 'relation' = 'type';
  quickTypeName = '';
  quickTypeParent = '';
  quickTypeDescription = '';
  quickRelName = '';
  quickRelSource = '';
  quickRelTarget = '';
  quickRelTransitive = false;
  addingType = false;
  addingViolationType: string | null = null;

  // Step 4: Interactive Type Verifier state
  verifyTypeQuery = '';
  inspectedClass: string | null = null;
  classLookupLoading = false;
  classLookupResult: TypedEntityMatchResponse | null = null;
  classLookupError: string | null = null;

  // Sample payload validator against bound schema rules
  testEntityTypeName = '';
  testSelectedEntityType: EntityTypeDefinition | null = null;
  testFieldValues: Record<string, any> = {};
  testRawJson = '{}';
  testValidating = false;
  testValidationChecked = false;
  testValidationResults: ValidationRule[] = [];
  testValidationError: string | null = null;

  // Derive from graph state
  deriving = false;
  savingDraft = false;
  derivedDraft: OntologySchema | null = null;
  deriveError: string | null = null;

  // Step 5: Governance, Metrics, Readiness, Answerability & Portability state
  readinessReport: OntologyReadinessReport | null = null;
  readinessLoading = false;
  answerabilityQuestion = '';
  answerabilityLoading = false;
  answerabilityReport: OntologyAnswerabilityReport | null = null;
  certifyingTarget: string | null = null;
  newMetricName = '';
  newMetricEntityType = '';
  newMetricExpression = '';
  newMetricUnit = '';
  newMetricGrain = '';
  savingMetric = false;
  metricError: string | null = null;
  exportFormat: 'ossie' | 'auto_ontology' | 'owl_turtle' | 'kompile_json' = 'ossie';
  exportResult: OntologyExportResult | null = null;
  exporting = false;
  importPayload = '';
  importReplace = false;
  importing = false;
  importMessage: string | null = null;
  importError: string | null = null;

  private readonly destroy$ = new Subject<void>();
  private conformanceSub?: Subscription;
  private owlSub?: Subscription;
  private classLookupSub?: Subscription;
  private boundSchemaSub?: Subscription;

  constructor(private ontologyService: GraphOntologyService,
              private processEngine: ProcessEngineService,
              private snackBar: MatSnackBar,
              @Optional() private kgraphActivation?: KgraphActivationService) {}

  ngOnInit(): void {
    this.loadOntologies();
    if (this.kgraphActivation) {
      this.kgraphActivation.activeKgraph$
        .pipe(takeUntil(this.destroy$))
        .subscribe(active => {
          if (active?.active && active.factSheetId != null && active.factSheetId === this.factSheetId) {
            this.ontologyService.invalidate(active.factSheetId);
          }
        });
    }
  }

  ngOnChanges(changes: SimpleChanges): void {
    if (changes['factSheetId']) {
      this.resetSheetState();
      if (this.factSheetId != null) {
        this.loadConformance();
        this.loadOwlStatus();
      }
    } else if (changes['refreshToken'] && !changes['refreshToken'].firstChange) {
      this.loadOntologies();
      if (this.factSheetId != null) {
        this.loadConformance(true);
        this.loadOwlStatus(true);
      }
    }
  }

  ngOnDestroy(): void {
    this.conformanceSub?.unsubscribe();
    this.owlSub?.unsubscribe();
    this.classLookupSub?.unsubscribe();
    this.boundSchemaSub?.unsubscribe();
    this.destroy$.next();
    this.destroy$.complete();
  }

  private resetSheetState(): void {
    this.conformanceSub?.unsubscribe();
    this.owlSub?.unsubscribe();
    this.classLookupSub?.unsubscribe();
    this.boundSchemaSub?.unsubscribe();
    this.report = null;
    this.boundSchema = null;
    this.conformanceError = null;
    this.owlStatus = null;
    this.owlError = null;
    this.entailmentFilter = 'ALL';
    this.filteredEntailmentTraces = [];
    this.sampleEntailmentRows = [];
    this.traceCounts = { INFERRED_TYPE: 0, FUZZY_TYPE: 0, INFERRED_RELATION: 0, INCONSISTENCY: 0 };
    this.expandedTraceKeys.clear();
    this.inspectedClass = null;
    this.classLookupResult = null;
    this.classLookupError = null;
    this.verifyTypeQuery = '';
    this.testEntityTypeName = '';
    this.testSelectedEntityType = null;
    this.testValidationChecked = false;
    this.testValidationResults = [];
    this.testValidationError = null;
    this.availableTypeNames = [];
  }

  loadOwlStatus(force = false): void {
    if (this.factSheetId == null) return;
    this.owlSub?.unsubscribe();
    this.owlLoading = true;
    this.owlError = null;
    this.owlSub = this.ontologyService.owl(this.factSheetId, force)
      .pipe(takeUntil(this.destroy$))
      .subscribe({
        next: (s) => {
          this.owlStatus = s;
          this.owlLoading = false;
          this.rebuildOwlDerivedViews();
          this.rebuildAvailableTypes();
        },
        error: (e) => {
          this.owlStatus = null;
          this.owlLoading = false;
          this.rebuildOwlDerivedViews();
          this.rebuildAvailableTypes();
          if (e?.status && e.status !== 404) {
            this.owlError = e?.error?.message || e?.message || 'Type check status unavailable';
          }
        }
      });
  }

  loadConformance(force = false): void {
    if (this.factSheetId == null) {
      return;
    }
    this.conformanceSub?.unsubscribe();
    this.loading = true;
    this.conformanceError = null;
    this.conformanceSub = this.ontologyService.conformance(this.factSheetId, force)
      .pipe(takeUntil(this.destroy$))
      .subscribe({
        next: (r) => {
          this.report = r;
          this.loading = false;
          if (r?.ontologyBound && r.ontologyId) {
            this.selectedOntologyId = r.ontologyId;
            this.loadBoundSchema(r.ontologyId, r.ontologyVersion || 1);
          } else {
            this.boundSchema = null;
            this.rebuildAvailableTypes();
          }
        },
        error: (e) => {
          this.loading = false;
          this.conformanceError = e?.error?.message || e?.message || 'Failed to load type check report';
          this.error('Failed to load type check report', e);
        }
      });
  }

  private loadBoundSchema(schemaId: string, version: number): void {
    if (typeof this.processEngine.getOntology !== 'function') {
      return;
    }
    this.boundSchemaSub?.unsubscribe();
    this.boundSchemaSub = this.processEngine.getOntology(schemaId, version)
      .pipe(takeUntil(this.destroy$))
      .subscribe({
        next: (schema) => {
          this.boundSchema = schema;
          this.rebuildAvailableTypes();
          if (this.testEntityTypeName) {
            this.onSelectTestEntityType(this.testEntityTypeName);
          } else if (schema?.entityTypes?.length) {
            this.onSelectTestEntityType(schema.entityTypes[0].name);
          }
        },
        error: () => {
          this.boundSchema = this.ontologies.find(o => o.id === schemaId) || null;
          this.rebuildAvailableTypes();
        }
      });
  }

  bind(): void {
    if (this.factSheetId == null || !this.selectedOntologyId) {
      return;
    }
    this.binding = true;
    this.ontologyService.bind(this.factSheetId, this.selectedOntologyId)
      .pipe(takeUntil(this.destroy$))
      .subscribe({
        next: () => {
          this.binding = false;
          this.ok('Type schema activated for this graph');
          this.loadConformance(true);
          this.loadOwlStatus(true);
          this.schemaChanged.emit();
        },
        error: (e) => { this.binding = false; this.error('Activation failed', e); }
      });
  }

  unbind(): void {
    if (this.factSheetId == null) {
      return;
    }
    this.binding = true;
    this.ontologyService.unbind(this.factSheetId)
      .pipe(takeUntil(this.destroy$))
      .subscribe({
        next: () => {
          this.binding = false;
          this.boundSchema = null;
          this.ok('Type schema deactivated');
          this.loadConformance(true);
          this.loadOwlStatus(true);
          this.schemaChanged.emit();
        },
        error: (e) => { this.binding = false; this.error('Deactivation failed', e); }
      });
  }

  /** Run the full type check & auto-classification pass (auto-provisions a schema if none is active). */
  classify(): void {
    if (this.factSheetId == null) return;
    this.classifying = true;
    this.ontologyService.classify(this.factSheetId)
      .pipe(takeUntil(this.destroy$))
      .subscribe({
        next: (r) => {
          this.classifying = false;
          if (!r.ontologyBound) {
            this.ok('Nothing checked: activate a type schema or crawl entities into this graph first');
          } else {
            this.ok(`Checked ${r.entitiesClassified} entities and inferred ${r.edgesMaterialized} links`);
          }
          this.loadOntologies();
          this.loadConformance(true);
          this.loadOwlStatus(true);
          this.schemaChanged.emit();
        },
        error: (e) => { this.classifying = false; this.error('Type check failed', e); }
      });
  }

  /** Re-run rule-based type inference only (skips AI suggestions). */
  runOwlOnly(): void {
    if (this.factSheetId == null) return;
    this.owlClassifying = true;
    this.ontologyService.classifyOwlOnly(this.factSheetId)
      .pipe(takeUntil(this.destroy$))
      .subscribe({
        next: (r) => {
          this.owlClassifying = false;
          if (!r.ontologyBound) {
            this.ok('Skipped: activate a type schema first');
          } else {
            this.ok(`Inferred ${r.inferredTypeCount} types and ${r.inferredRelationCount} relationships from current rules`);
          }
          this.loadConformance(true);
          this.loadOwlStatus(true);
        },
        error: (e) => { this.owlClassifying = false; this.error('Rule-based check failed', e); }
      });
  }

  /** Ask AI to suggest missing entity types and aliases, then refresh inferred facts. */
  induceTypes(): void {
    if (this.factSheetId == null || this.inducingTypes) return;
    const factSheetId = this.factSheetId;
    this.inducingTypes = true;

    this.ontologyService.classifyOwlOnly(factSheetId).pipe(
      switchMap((firstPass) => {
        if (!firstPass.ontologyBound) {
          return of({
            induction: { changed: false, aliasesAdded: 0, typesAdded: 0, version: 0 },
            classification: firstPass
          });
        }
        return this.ontologyService.induceTypes(factSheetId).pipe(
          switchMap((induction) => {
            if (!induction.changed) {
              return of({ induction, classification: firstPass });
            }
            return this.ontologyService.classifyOwlOnly(factSheetId).pipe(
              map((classification) => ({ induction, classification }))
            );
          })
        );
      })
    ).subscribe({
      next: ({ induction, classification }) => {
        this.inducingTypes = false;
        if (!classification.ontologyBound) {
          this.ok('Skipped: activate a type schema first');
        } else if (induction.changed) {
          this.ok(`Added ${induction.typesAdded} missing types and ${induction.aliasesAdded} aliases`);
        } else {
          this.ok('No new type gaps found; graph check refreshed');
        }
        this.loadOntologies();
        this.loadConformance(true);
        this.loadOwlStatus(true);
        this.schemaChanged.emit();
      },
      error: (e) => { this.inducingTypes = false; this.error('AI type suggestion failed', e); }
    });
  }

  /** Save the derived draft and optionally activate it on the current graph in one click. */
  saveDraft(activateImmediately = true): void {
    if (!this.derivedDraft || this.savingDraft) return;
    this.savingDraft = true;
    const draftToSave: OntologySchema = {
      ...this.derivedDraft,
      name: this.derivedDraft.name?.trim() || `Graph Schema #${this.factSheetId ?? 1}`
    };

    this.processEngine.createOntology(draftToSave)
      .pipe(takeUntil(this.destroy$))
      .subscribe({
        next: (saved) => {
          this.ontologies = [...this.ontologies.filter(o => o.id !== saved.id), saved];
          this.selectedOntologyId = saved.id || null;
          if (activateImmediately && saved.id && this.factSheetId != null) {
            this.ontologyService.bind(this.factSheetId, saved.id, saved.version)
              .pipe(takeUntil(this.destroy$))
              .subscribe({
                next: () => {
                  this.savingDraft = false;
                  this.derivedDraft = null;
                  this.ok(`Saved and activated "${saved.name}"`);
                  this.loadConformance(true);
                  this.loadOwlStatus(true);
                  this.schemaChanged.emit();
                },
                error: (e) => {
                  this.savingDraft = false;
                  this.error('Saved schema, but activation failed', e);
                }
              });
          } else {
            this.savingDraft = false;
            this.derivedDraft = null;
            this.ok(`Saved "${saved.name}" — click Activate to use it on this graph`);
            this.schemaChanged.emit();
          }
        },
        error: (e) => {
          this.savingDraft = false;
          this.error('Could not save draft schema', e);
        }
      });
  }

  /** Inline Step 2: add a new Entity Type directly to the active schema, rebind, and recheck. */
  addQuickEntityType(): void {
    const name = this.quickTypeName.trim();
    if (!name || this.addingType) return;
    const parentType = this.quickTypeParent.trim() || undefined;
    const description = this.quickTypeDescription.trim() || undefined;

    this.appendToActiveSchema(
      (schema) => {
        const existing = schema.entityTypes || [];
        if (existing.some(et => et.name.toLowerCase() === name.toLowerCase())) {
          throw new Error(`Type "${name}" already exists in this schema`);
        }
        const nextType: EntityTypeDefinition = {
          name,
          parentType,
          description,
          classification: 'REFERENCE',
          fields: []
        };
        return { ...schema, entityTypes: [...existing, nextType] };
      },
      `Added type "${name}"`,
      () => {
        this.quickTypeName = '';
        this.quickTypeParent = '';
        this.quickTypeDescription = '';
      }
    );
  }

  /** One-click fix on an "Unknown type" violation row. */
  quickAddTypeFromViolation(typeName: string): void {
    const clean = (typeName || '').trim();
    if (!clean || this.addingType) return;
    this.addingViolationType = clean;
    this.appendToActiveSchema(
      (schema) => {
        const existing = schema.entityTypes || [];
        if (existing.some(et => et.name.toLowerCase() === clean.toLowerCase())) {
          return schema;
        }
        const nextType: EntityTypeDefinition = {
          name: clean,
          classification: 'REFERENCE',
          fields: []
        };
        return { ...schema, entityTypes: [...existing, nextType] };
      },
      `Added "${clean}" to schema and re-checked`,
      () => { this.addingViolationType = null; },
      () => { this.addingViolationType = null; }
    );
  }

  /** Inline Step 2: add a new Relationship rule directly to the active schema, rebind, and recheck. */
  addQuickRelationship(): void {
    const type = this.quickRelName.trim();
    const sourceEntityType = this.quickRelSource.trim();
    const targetEntityType = this.quickRelTarget.trim();
    if (!type || !sourceEntityType || !targetEntityType || this.addingType) return;

    this.appendToActiveSchema(
      (schema) => {
        const existing = schema.relationshipTypes || [];
        const nextRel: RelationshipTypeDefinition = {
          type,
          sourceEntityType,
          targetEntityType,
          transitive: this.quickRelTransitive || undefined
        };
        return { ...schema, relationshipTypes: [...existing, nextRel] };
      },
      `Added relationship "${sourceEntityType} → ${type} → ${targetEntityType}"`,
      () => {
        this.quickRelName = '';
        this.quickRelSource = '';
        this.quickRelTarget = '';
        this.quickRelTransitive = false;
      }
    );
  }

  private appendToActiveSchema(
    mutate: (schema: OntologySchema) => OntologySchema,
    successMsg: string,
    onSuccess?: () => void,
    onError?: () => void
  ): void {
    if (this.factSheetId == null || !this.report?.ontologyBound || !this.report.ontologyId) {
      this.ok('Activate a type schema in Step 1 first');
      onError?.();
      return;
    }
    const schemaId = this.report.ontologyId;
    const version = this.report.ontologyVersion || 1;
    this.addingType = true;

    const cachedSchema = this.boundSchema;
    const load$ = cachedSchema && cachedSchema.id === schemaId
      ? of(cachedSchema)
      : this.processEngine.getOntology(schemaId, version);

    load$.pipe(
      switchMap((current) => {
        const updated = mutate(current);
        return this.processEngine.updateOntology(schemaId, updated);
      }),
      switchMap((saved) =>
        this.ontologyService.bind(this.factSheetId!, saved.id || schemaId, saved.version).pipe(
          map(() => saved)
        )
      ),
      takeUntil(this.destroy$)
    ).subscribe({
      next: (saved) => {
        this.addingType = false;
        this.boundSchema = saved;
        this.ok(successMsg);
        onSuccess?.();
        this.loadOntologies();
        this.loadConformance(true);
        this.loadOwlStatus(true);
        this.schemaChanged.emit();
      },
      error: (e) => {
        this.addingType = false;
        onError?.();
        this.error('Could not update schema', e);
      }
    });
  }

  pct(v: number | null | undefined): string {
    return v == null ? '—' : (v * 100).toFixed(1) + '%';
  }

  /** Humanize an inferred-fact string into plain English. */
  entailmentProse(e: string): string {
    if (!e) return e;
    let m: RegExpMatchArray | null;
    if ((m = e.match(/^domain\(([^)]+)\)\s*⊑\s*(.+)$/))) return `${m[1].trim()} must start from a ${m[2].trim()}`;
    if ((m = e.match(/^range\(([^)]+)\)\s*⊑\s*(.+)$/))) return `${m[1].trim()} must point to a ${m[2].trim()}`;
    if ((m = e.match(/^(.+?)\s*⊑\s*(.+)$/))) return `${m[1].trim()} is a kind of ${m[2].trim()}`;
    if ((m = e.match(/^(.+?)\s*∈\s*(.+)$/))) return `${m[1].trim()} is a ${m[2].trim()}`;
    if ((m = e.match(/^(.+?)\s+is transitive/i))) return `${m[1].trim()} relationships chain across hops`;
    return e;
  }

  /** Derive an unsaved type schema draft from the current graph. */
  deriveFromGraph(): void {
    if (this.factSheetId == null || this.deriving) return;
    this.deriving = true;
    this.derivedDraft = null;
    this.deriveError = null;

    const request: DeriveOntologyRequest = {
      factSheetId: this.factSheetId,
      includeRelationships: true,
      includeValidationRules: false,
    };

    this.processEngine.deriveOntology(request).subscribe({
      next: (draft) => {
        this.deriving = false;
        this.derivedDraft = draft;
        this.loadOntologies();
        this.ok('Draft types detected — click "Save & Activate" below to turn on type checking.');
      },
      error: (e) => {
        this.deriving = false;
        this.deriveError = e?.error?.message || e?.message || 'Derivation failed';
        this.error('Auto-detect failed', e);
      },
    });
  }

  /** Dismiss the derived draft panel. */
  dismissDraft(): void {
    this.derivedDraft = null;
    this.deriveError = null;
  }

  setEntailmentFilter(kind: 'ALL' | OwlEntailmentKind): void {
    if (this.entailmentFilter === kind) return;
    this.entailmentFilter = kind;
    this.expandedTraceKeys.clear();
    this.rebuildFilteredTraces();
  }

  private rebuildOwlDerivedViews(): void {
    const traces = this.owlStatus?.entailmentTraces || [];
    const counts: Record<OwlEntailmentKind, number> = {
      INFERRED_TYPE: 0,
      FUZZY_TYPE: 0,
      INFERRED_RELATION: 0,
      INCONSISTENCY: 0
    };
    for (const t of traces) {
      if (t.kind in counts) {
        counts[t.kind]++;
      }
    }
    this.traceCounts = counts;
    this.sampleEntailmentRows = (this.owlStatus?.sampleEntailments || []).map(raw => ({
      raw,
      prose: this.entailmentProse(raw)
    }));
    this.rebuildFilteredTraces();
  }

  private rebuildFilteredTraces(): void {
    const traces = this.owlStatus?.entailmentTraces || [];
    this.filteredEntailmentTraces = this.entailmentFilter === 'ALL'
      ? traces
      : traces.filter(t => t.kind === this.entailmentFilter);
  }

  private rebuildAvailableTypes(): void {
    const names = new Set<string>();
    for (const et of this.boundSchema?.entityTypes || []) {
      if (et.name) names.add(et.name);
    }
    for (const cls of this.owlStatus?.schema?.classes || []) {
      if (cls.name) names.add(cls.name);
    }
    this.availableTypeNames = Array.from(names).sort((a, b) => a.localeCompare(b));
  }

  countTracesByKind(kind: OwlEntailmentKind): number {
    return this.traceCounts[kind] || 0;
  }

  trackByIndex = (index: number): number => index;
  trackByClassName = (_: number, cls: { name: string }): string => cls.name;
  trackByNodeId = (_: number, item: { nodeId: string }): string => item.nodeId;

  toggleTraceExpanded(index: number): void {
    if (this.expandedTraceKeys.has(index)) {
      this.expandedTraceKeys.delete(index);
    } else {
      this.expandedTraceKeys.add(index);
    }
  }

  entailmentKindLabel(kind: OwlEntailmentKind): string {
    switch (kind) {
      case 'INFERRED_TYPE': return 'inherited type';
      case 'FUZZY_TYPE': return 'likely type';
      case 'INFERRED_RELATION': return 'inferred link';
      case 'INCONSISTENCY': return 'conflict';
      default: return kind;
    }
  }

  onFocusEntity(nodeId: string | null | undefined): void {
    if (nodeId) {
      this.focusNode.emit(nodeId);
    }
  }

  /** Step 4: Verify which graph entities match a given type (direct or inherited). */
  runVerifyTypeLookup(): void {
    const q = this.verifyTypeQuery.trim();
    if (!q) return;
    this.inspectSchemaClass(q, true);
  }

  /** Inspect entities matching a schema type (direct + inherited). */
  inspectSchemaClass(className: string, forceOpen = false): void {
    if (this.factSheetId == null || !className) return;
    if (!forceOpen && this.inspectedClass === className) {
      this.inspectedClass = null;
      this.classLookupResult = null;
      this.classLookupError = null;
      return;
    }
    this.verifyTypeQuery = className;
    this.inspectedClass = className;
    this.classLookupLoading = true;
    this.classLookupResult = null;
    this.classLookupError = null;
    if (typeof this.ontologyService.entitiesByType !== 'function') {
      this.classLookupLoading = false;
      return;
    }
    this.classLookupSub?.unsubscribe();
    this.classLookupSub = this.ontologyService.entitiesByType(this.factSheetId, className, true, 0)
      .pipe(takeUntil(this.destroy$))
      .subscribe({
        next: (res) => {
          this.classLookupResult = res;
          this.classLookupLoading = false;
        },
        error: (e) => {
          this.classLookupLoading = false;
          this.classLookupError = e?.error?.message || e?.message || 'Entity lookup failed';
        }
      });
  }

  /** Step 4: Select a schema type for sample payload verification. */
  onSelectTestEntityType(typeName: string): void {
    this.testEntityTypeName = typeName;
    this.testValidationChecked = false;
    this.testValidationResults = [];
    this.testValidationError = null;
    const found = (this.boundSchema?.entityTypes || []).find(et => et.name === typeName) || null;
    this.testSelectedEntityType = found;
    const initial: Record<string, any> = {};
    for (const f of found?.fields || []) {
      const upper = (f.type || '').toUpperCase();
      if (upper === 'BOOLEAN') initial[f.name] = false;
      else if (upper === 'NUMBER' || upper === 'INTEGER') initial[f.name] = f.min ?? 0;
      else if (f.enumValues?.length) initial[f.name] = f.enumValues[0];
      else initial[f.name] = f.defaultValue ?? '';
    }
    this.testFieldValues = initial;
    this.testRawJson = JSON.stringify(initial, null, 2);
  }

  /** Run POST /api/process/ontology/{id}/validate on the user's sample entity payload. */
  runSampleValidation(): void {
    if (!this.boundSchema?.id || !this.testEntityTypeName || this.testValidating) return;
    let payload: Record<string, any> = {};
    if (this.testSelectedEntityType?.fields?.length) {
      payload = { ...this.testFieldValues };
    } else {
      try {
        payload = JSON.parse(this.testRawJson || '{}');
      } catch {
        this.testValidationError = 'Sample JSON is not valid JSON.';
        return;
      }
    }
    this.testValidating = true;
    this.testValidationError = null;
    this.testValidationChecked = false;
    this.processEngine.validateData(
      this.boundSchema.id,
      this.testEntityTypeName,
      this.boundSchema.version ?? 1,
      payload
    ).pipe(takeUntil(this.destroy$)).subscribe({
      next: (violations) => {
        this.testValidating = false;
        this.testValidationChecked = true;
        this.testValidationResults = violations || [];
      },
      error: (e) => {
        this.testValidating = false;
        this.testValidationError = e?.error?.message || e?.message || 'Validation failed';
      }
    });
  }

  openTypeBuilder(schemaId?: string | null): void {
    this.openBuilder.emit(schemaId ?? this.boundSchema?.id ?? this.selectedOntologyId ?? null);
  }

  runReadinessCheck(): void {
    if (this.factSheetId == null || this.readinessLoading) return;
    this.readinessLoading = true;
    this.ontologyService.readiness(this.factSheetId)
      .pipe(takeUntil(this.destroy$))
      .subscribe({
        next: (r) => {
          this.readinessLoading = false;
          this.readinessReport = r;
        },
        error: (e) => {
          this.readinessLoading = false;
          this.error('Readiness check failed', e);
        }
      });
  }

  runAnswerabilityCheck(): void {
    if (this.factSheetId == null || !this.answerabilityQuestion.trim() || this.answerabilityLoading) return;
    this.answerabilityLoading = true;
    this.ontologyService.checkAnswerable(this.factSheetId, this.answerabilityQuestion.trim())
      .pipe(takeUntil(this.destroy$))
      .subscribe({
        next: (r) => {
          this.answerabilityLoading = false;
          this.answerabilityReport = r;
        },
        error: (e) => {
          this.answerabilityLoading = false;
          this.error('Answerability check failed', e);
        }
      });
  }

  toggleEntityCertification(et: EntityTypeDefinition): void {
    if (!this.boundSchema?.id || this.certifyingTarget) return;
    const nextState = !(et.certification?.certified || (et.certification?.nameCertified && et.certification?.descriptionCertified));
    this.certifyingTarget = et.name;
    this.ontologyService.certify(this.boundSchema.id, {
      targetKind: 'ENTITY_TYPE',
      targetName: et.name,
      certified: nextState,
      certifiedBy: 'ui-user'
    }).pipe(takeUntil(this.destroy$)).subscribe({
      next: (updated) => {
        this.certifyingTarget = null;
        this.boundSchema = updated;
        this.ok(`${et.name} ${nextState ? 'certified' : 'uncertified'} (v${updated.version})`);
        this.schemaChanged.emit();
      },
      error: (e) => {
        this.certifyingTarget = null;
        this.error('Certification update failed', e);
      }
    });
  }

  addGovernedMetric(): void {
    if (!this.boundSchema?.id || !this.newMetricName.trim() || !this.newMetricExpression.trim() || this.savingMetric) {
      return;
    }
    this.savingMetric = true;
    this.metricError = null;
    const metric: MetricDefinition = {
      name: this.newMetricName.trim(),
      entityType: this.newMetricEntityType || undefined,
      expression: this.newMetricExpression.trim(),
      dialect: 'SQL',
      unit: this.newMetricUnit.trim() || undefined,
      grain: this.newMetricGrain.trim() || undefined
    };
    this.ontologyService.addMetric(this.boundSchema.id, metric, true)
      .pipe(takeUntil(this.destroy$))
      .subscribe({
        next: (updated) => {
          this.savingMetric = false;
          this.boundSchema = updated;
          this.newMetricName = '';
          this.newMetricExpression = '';
          this.newMetricUnit = '';
          this.newMetricGrain = '';
          this.ok(`Added governed metric (v${updated.version})`);
          this.schemaChanged.emit();
        },
        error: (e) => {
          this.savingMetric = false;
          const issues = e?.error?.issues;
          this.metricError = Array.isArray(issues) && issues.length
            ? issues.map((i: any) => i.message).join('; ')
            : (e?.error?.error || e?.message || 'Metric validation failed');
        }
      });
  }

  removeGovernedMetric(metricId: string | undefined): void {
    if (!this.boundSchema?.id || !metricId) return;
    this.ontologyService.deleteMetric(this.boundSchema.id, metricId)
      .pipe(takeUntil(this.destroy$))
      .subscribe({
        next: (updated) => {
          this.boundSchema = updated;
          this.ok(`Removed metric (v${updated.version})`);
          this.schemaChanged.emit();
        },
        error: (e) => this.error('Delete metric failed', e)
      });
  }

  exportBoundOntology(): void {
    if (!this.boundSchema?.id || this.exporting) return;
    this.exporting = true;
    this.ontologyService.exportOntology(this.boundSchema.id, this.exportFormat, this.boundSchema.version)
      .pipe(takeUntil(this.destroy$))
      .subscribe({
        next: (res) => {
          this.exporting = false;
          this.exportResult = res;
        },
        error: (e) => {
          this.exporting = false;
          this.error('Export failed', e);
        }
      });
  }

  importOntologyPayload(dryRun: boolean): void {
    if (!this.importPayload.trim() || this.importing) return;
    this.importing = true;
    this.importError = null;
    this.importMessage = null;
    this.ontologyService.importOntology({
      content: this.importPayload,
      targetOntologyId: this.boundSchema?.id,
      replace: this.importReplace,
      dryRun
    }).pipe(takeUntil(this.destroy$)).subscribe({
      next: (res) => {
        this.importing = false;
        const diff = res?.conflictReport?.diff;
        this.importMessage = dryRun
          ? `Dry-run clean (${res?.detectedFormat}): +${diff?.entitiesAdded || 0} entities, ~${diff?.entitiesUpdated || 0} updated, +${diff?.metricsAdded || 0} metrics.`
          : `Imported ${res?.schema?.name || 'ontology'} v${res?.schema?.version || 1} (${res?.detectedFormat}).`;
        if (!dryRun && res?.schema) {
          this.boundSchema = res.schema;
          this.loadOntologies();
          this.schemaChanged.emit();
        }
      },
      error: (e) => {
        this.importing = false;
        const conflicts = e?.error?.detail?.conflicts;
        this.importError = Array.isArray(conflicts) && conflicts.length
          ? conflicts.map((c: any) => `[${c.kind}] ${c.message}`).join(' | ')
          : (e?.error?.error || e?.message || 'Import failed');
      }
    });
  }

  private loadOntologies(): void {
    this.processEngine.listOntologies().subscribe({
      next: (o) => (this.ontologies = o || []),
      error: () => { /* listing is best-effort; binding can still be inspected */ }
    });
  }

  private ok(msg: string): void {
    this.snackBar.open(msg, 'OK', { duration: 2800 });
  }

  private error(prefix: string, e: any): void {
    this.snackBar.open(`${prefix}: ${e?.error?.message || e?.message || 'error'}`, 'Dismiss', { duration: 5000 });
  }
}
