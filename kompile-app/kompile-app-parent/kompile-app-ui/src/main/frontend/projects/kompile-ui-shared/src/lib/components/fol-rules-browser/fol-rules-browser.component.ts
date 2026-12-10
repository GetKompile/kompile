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

import { Component, Input, OnChanges, OnDestroy, Optional, SimpleChanges } from '@angular/core';
import { CommonModule } from '@angular/common';
import { FormsModule } from '@angular/forms';
import { Subject, takeUntil } from 'rxjs';
import { MatButtonModule } from '@angular/material/button';
import { MatIconModule } from '@angular/material/icon';
import { MatCardModule } from '@angular/material/card';
import { MatProgressSpinnerModule } from '@angular/material/progress-spinner';
import { MatFormFieldModule } from '@angular/material/form-field';
import { MatInputModule } from '@angular/material/input';
import { MatSelectModule } from '@angular/material/select';
import { MatTooltipModule } from '@angular/material/tooltip';
import { MatSnackBar, MatSnackBarModule } from '@angular/material/snack-bar';
import { MatChipsModule } from '@angular/material/chips';
import {
  EntailmentSummary,
  FolRuleMode,
  GraphFolRulesService,
  RuleDto,
  RulePreviewResult
} from '../../services/graph-fol-rules.service';
import { KbGroundingService } from '../../services/kb-grounding.service';
import { GraphCatalogService } from '../../services/graph-catalog.service';

/** All valid rule kind filter values (plus 'ALL' for no filter). */
export type RuleKindFilter = 'ALL' | 'CUSTOM_FOL' | 'CUSTOM_PSL' | 'PSL' | 'ONTOLOGY' | 'FILE_PSL';

export type WizardPattern = 'implication' | 'twoHop' | 'transitive' | 'typedRelation' | 'custom';

export interface WizardAtomDraft {
  predicate: string;
  arity: 1 | 2;
  arg1: string;
  arg2: string;
  negated: boolean;
}

export interface DiscoveredPredicateOption {
  name: string;
  arity: 1 | 2;
  count: number;
  source: 'kb' | 'relation' | 'type';
}

/**
 * First-Order Logic (FOL) & Probabilistic Rules Workbench.
 *
 * Displays all active rules for a fact sheet — user-authored true FOL rules (normal deductive
 * entailment + hard PSL constraints), user-authored probabilistic rules, auto-generated PSL rules,
 * ontology DOMAIN/RANGE rules, and project .psl files — and includes a guided 4-step Wizard for
 * adding new FOL rules with live entailment preview.
 */
@Component({
  selector: 'app-fol-rules-browser',
  standalone: true,
  imports: [
    CommonModule,
    FormsModule,
    MatButtonModule,
    MatIconModule,
    MatCardModule,
    MatProgressSpinnerModule,
    MatFormFieldModule,
    MatInputModule,
    MatSelectModule,
    MatTooltipModule,
    MatSnackBarModule,
    MatChipsModule
  ],
  templateUrl: './fol-rules-browser.component.html',
  styleUrls: ['./fol-rules-browser.component.css']
})
export class FolRulesBrowserComponent implements OnChanges, OnDestroy {

  /** The fact sheet whose rules to display. Pass null to show the empty state. */
  @Input() factSheetId: number | null = null;

  /** All rules returned by the backend. */
  allRules: RuleDto[] = [];

  /** The currently visible rules after applying the kind filter. */
  filteredRules: RuleDto[] = [];

  /** Which rule kind is currently selected in the filter dropdown. */
  kindFilter: RuleKindFilter = 'ALL';

  /** Set of expanded rule indices (by position in filteredRules). */
  expandedIndices = new Set<number>();

  /** Denominator for the weight bar: the largest finite rule weight, floored at 1.0. */
  maxWeight = 1.0;

  loading = false;
  entailing = false;
  deletingId: string | null = null;

  /** Latest normal deductive entailment result banner. */
  latestEntailment: EntailmentSummary | null = null;
  latestEntailmentIncludedPsl = false;

  // ── Guided FOL Rule Creation Wizard state ──────────────────────────────────
  wizardOpen = false;
  wizardStep: 1 | 2 | 3 | 4 = 1;
  wizardPattern: WizardPattern = 'twoHop';
  wizardMode: FolRuleMode = 'ENTAILMENT_AND_PSL';
  wizardName = '';
  wizardDescription = '';
  wizardWeight = 1.5;
  wizardDistinctGuard = false;
  wizardDistinctA = 'X';
  wizardDistinctB = 'Z';
  wizardUseRawOverride = false;
  wizardRawRuleText = '';
  wizardRunProbabilisticOnSave = false;

  wizardBody: WizardAtomDraft[] = [
    { predicate: '', arity: 2, arg1: 'X', arg2: 'Y', negated: false },
    { predicate: '', arity: 2, arg1: 'Y', arg2: 'Z', negated: false }
  ];
  wizardHead: WizardAtomDraft = { predicate: '', arity: 2, arg1: 'X', arg2: 'Z', negated: false };

  discoveredPredicates: DiscoveredPredicateOption[] = [];
  wizardPreviewLoading = false;
  wizardPreview: RulePreviewResult | null = null;
  wizardSaving = false;
  wizardError = '';

  readonly variableChoices = ['X', 'Y', 'Z', 'W'];

  readonly kindOptions: { value: RuleKindFilter; label: string }[] = [
    { value: 'ALL',        label: 'All kinds' },
    { value: 'CUSTOM_FOL', label: 'True FOL (Entailment + Hard PSL)' },
    { value: 'CUSTOM_PSL', label: 'Custom Probabilistic (Soft)' },
    { value: 'PSL',        label: 'Auto PSL (FactStore)' },
    { value: 'ONTOLOGY',   label: 'Ontology (DOMAIN/RANGE)' },
    { value: 'FILE_PSL',   label: 'File (.psl)' }
  ];

  readonly wizardPatterns: { id: WizardPattern; title: string; subtitle: string; icon: string }[] = [
    {
      id: 'implication',
      title: 'Direct Implication (A → B)',
      subtitle: 'If X relates to Y via one link, entail a new relationship or property.',
      icon: 'arrow_forward'
    },
    {
      id: 'twoHop',
      title: 'Two-Hop Chain (A & B → C)',
      subtitle: 'Combine two linked facts (X → Y and Y → Z) to entail a direct link X → Z.',
      icon: 'hub'
    },
    {
      id: 'transitive',
      title: 'Transitive Closure',
      subtitle: 'If P(X, Y) and P(Y, Z), entail P(X, Z) across any number of hops.',
      icon: 'repeat'
    },
    {
      id: 'typedRelation',
      title: 'Type-Constrained Rule',
      subtitle: 'Require X to have an entity type plus a relation to entail a conclusion.',
      icon: 'category'
    },
    {
      id: 'custom',
      title: 'Custom Multi-Condition',
      subtitle: 'Build an arbitrary first-order rule with any number of conditions.',
      icon: 'tune'
    }
  ];

  private readonly destroy$ = new Subject<void>();

  constructor(
    private rulesService: GraphFolRulesService,
    private snackBar: MatSnackBar,
    @Optional() private kbGrounding?: KbGroundingService,
    @Optional() private graphCatalog?: GraphCatalogService
  ) {}

  ngOnChanges(changes: SimpleChanges): void {
    if (changes['factSheetId']) {
      this.allRules = [];
      this.filteredRules = [];
      this.expandedIndices.clear();
      this.latestEntailment = null;
      this.wizardPreview = null;
      this.discoveredPredicates = [];
      if (this.factSheetId != null) {
        this.refresh();
        this.loadDiscoveredPredicates();
      }
    }
  }

  ngOnDestroy(): void {
    this.destroy$.next();
    this.destroy$.complete();
  }

  refresh(): void {
    if (this.factSheetId == null) return;
    this.loading = true;
    this.expandedIndices.clear();
    this.rulesService.getRules(this.factSheetId).subscribe({
      next: (rules) => {
        this.allRules = rules;
        this.maxWeight = this.computeMaxWeight(rules);
        this.applyFilter();
        this.loading = false;
      },
      error: (err) => {
        this.loading = false;
        this.error('Failed to load rules', err);
      }
    });
  }

  // ── Guided Wizard Actions ──────────────────────────────────────────────────

  openWizard(): void {
    this.wizardOpen = true;
    this.wizardStep = 1;
    this.wizardError = '';
    this.wizardPreview = null;
    this.wizardUseRawOverride = false;
    if (this.discoveredPredicates.length === 0) {
      this.loadDiscoveredPredicates();
    }
    this.applyWizardPattern(this.wizardPattern);
  }

  closeWizard(): void {
    this.wizardOpen = false;
    this.wizardError = '';
    this.wizardPreview = null;
  }

  selectWizardPattern(pattern: WizardPattern): void {
    this.wizardPattern = pattern;
    this.applyWizardPattern(pattern);
    this.wizardPreview = null;
  }

  selectWizardMode(mode: FolRuleMode): void {
    this.wizardMode = mode;
    this.wizardPreview = null;
    this.syncRawRulePreview();
  }

  applyWizardPattern(pattern: WizardPattern): void {
    const binaryPreds = this.discoveredPredicates.filter(p => p.arity === 2).map(p => p.name);
    const unaryPreds = this.discoveredPredicates.filter(p => p.arity === 1).map(p => p.name);
    const p1 = binaryPreds[0] || 'works_at';
    const p2 = binaryPreds[1] || binaryPreds[0] || 'located_in';
    const typePred = unaryPreds[0] || 'has_type_person';

    this.wizardDistinctGuard = false;
    if (pattern === 'implication') {
      this.wizardBody = [{ predicate: p1, arity: 2, arg1: 'X', arg2: 'Y', negated: false }];
      this.wizardHead = { predicate: `entailed_${p1}`, arity: 2, arg1: 'X', arg2: 'Y', negated: false };
      this.wizardName = `${p1} implies entailed_${p1}`;
    } else if (pattern === 'twoHop') {
      this.wizardBody = [
        { predicate: p1, arity: 2, arg1: 'X', arg2: 'Y', negated: false },
        { predicate: p2, arity: 2, arg1: 'Y', arg2: 'Z', negated: false }
      ];
      this.wizardHead = { predicate: 'inferred_link', arity: 2, arg1: 'X', arg2: 'Z', negated: false };
      this.wizardName = `${p1} + ${p2} chain`;
    } else if (pattern === 'transitive') {
      this.wizardBody = [
        { predicate: p1, arity: 2, arg1: 'X', arg2: 'Y', negated: false },
        { predicate: p1, arity: 2, arg1: 'Y', arg2: 'Z', negated: false }
      ];
      this.wizardHead = { predicate: p1, arity: 2, arg1: 'X', arg2: 'Z', negated: false };
      this.wizardDistinctGuard = true;
      this.wizardDistinctA = 'X';
      this.wizardDistinctB = 'Z';
      this.wizardName = `Transitive ${p1}`;
    } else if (pattern === 'typedRelation') {
      this.wizardBody = [
        { predicate: typePred, arity: 1, arg1: 'X', arg2: '', negated: false },
        { predicate: p1, arity: 2, arg1: 'X', arg2: 'Y', negated: false }
      ];
      this.wizardHead = { predicate: `qualified_${p1}`, arity: 2, arg1: 'X', arg2: 'Y', negated: false };
      this.wizardName = `Typed ${p1}`;
    } else {
      if (this.wizardBody.length === 0) {
        this.wizardBody = [{ predicate: p1, arity: 2, arg1: 'X', arg2: 'Y', negated: false }];
      }
      if (!this.wizardHead.predicate) {
        this.wizardHead = { predicate: 'inferred_fact', arity: 2, arg1: 'X', arg2: 'Y', negated: false };
      }
    }
    this.syncRawRulePreview();
  }

  addBodyCondition(): void {
    const fallback = this.discoveredPredicates.find(p => p.arity === 2)?.name || 'related_to';
    this.wizardBody = [
      ...this.wizardBody,
      { predicate: fallback, arity: 2, arg1: 'Y', arg2: 'Z', negated: false }
    ];
    this.wizardPreview = null;
    this.syncRawRulePreview();
  }

  removeBodyCondition(index: number): void {
    if (this.wizardBody.length <= 1) return;
    this.wizardBody = this.wizardBody.filter((_, i) => i !== index);
    this.wizardPreview = null;
    this.syncRawRulePreview();
  }

  onBodyPredicateSelected(cond: WizardAtomDraft, predName: string): void {
    cond.predicate = predName;
    const match = this.discoveredPredicates.find(p => p.name === predName);
    if (match) {
      cond.arity = match.arity;
      if (cond.arity === 2 && !cond.arg2) cond.arg2 = cond.arg1 === 'X' ? 'Y' : 'Z';
    }
    this.wizardPreview = null;
    this.syncRawRulePreview();
  }

  onWizardDraftChanged(): void {
    this.wizardPreview = null;
    this.syncRawRulePreview();
  }

  /** Assemble canonical FOL / PSL rule text from the structured Wizard steps. */
  buildRuleTextFromWizard(): string {
    if (this.wizardUseRawOverride && this.wizardRawRuleText.trim()) {
      return this.wizardRawRuleText.trim();
    }
    const bodyParts: string[] = [];
    for (const c of this.wizardBody) {
      const pred = this.sanitizePredicate(c.predicate);
      if (!pred) continue;
      const args = c.arity === 1
        ? [this.normalizeTerm(c.arg1 || 'X')]
        : [this.normalizeTerm(c.arg1 || 'X'), this.normalizeTerm(c.arg2 || 'Y')];
      bodyParts.push(`${c.negated ? '~' : ''}${pred}(${args.join(', ')})`);
    }
    if (this.wizardDistinctGuard && this.wizardDistinctA && this.wizardDistinctB) {
      bodyParts.push(`(${this.normalizeTerm(this.wizardDistinctA)} != ${this.normalizeTerm(this.wizardDistinctB)})`);
    }
    const headPred = this.sanitizePredicate(this.wizardHead.predicate);
    const headArgs = this.wizardHead.arity === 1
      ? [this.normalizeTerm(this.wizardHead.arg1 || 'X')]
      : [this.normalizeTerm(this.wizardHead.arg1 || 'X'), this.normalizeTerm(this.wizardHead.arg2 || 'Y')];
    const headAtom = headPred
      ? `${this.wizardHead.negated ? '~' : ''}${headPred}(${headArgs.join(', ')})`
      : '';

    const core = bodyParts.length > 0
      ? `${bodyParts.join(' & ')} -> ${headAtom}`
      : headAtom;

    if (!headAtom) return '';
    if (this.wizardMode === 'PROBABILISTIC') {
      const w = Number.isFinite(this.wizardWeight) && this.wizardWeight > 0 ? this.wizardWeight : 1.0;
      return `${w.toFixed(1)}: ${core} ^2`;
    }
    return `${core} .`;
  }

  plainEnglishPreview(): string {
    const conds = this.wizardBody
      .filter(c => c.predicate.trim())
      .map(c => {
        const neg = c.negated ? 'NOT ' : '';
        return c.arity === 1
          ? `${neg}${c.predicate}(${c.arg1 || 'X'})`
          : `${neg}${c.predicate}(${c.arg1 || 'X'}, ${c.arg2 || 'Y'})`;
      });
    const head = this.wizardHead.predicate.trim()
      ? (this.wizardHead.arity === 1
          ? `${this.wizardHead.predicate}(${this.wizardHead.arg1 || 'X'})`
          : `${this.wizardHead.predicate}(${this.wizardHead.arg1 || 'X'}, ${this.wizardHead.arg2 || 'Y'})`)
      : '…';
    const modeLabel = this.modeLabel(this.wizardMode);
    return `IF ${conds.join(' AND ') || '…'} THEN ${head} [${modeLabel}]`;
  }

  syncRawRulePreview(): void {
    if (!this.wizardUseRawOverride) {
      this.wizardRawRuleText = this.buildRuleTextFromWizard();
    }
  }

  goToWizardStep(step: 1 | 2 | 3 | 4): void {
    this.wizardError = '';
    this.wizardStep = step;
    if (step === 4) {
      this.syncRawRulePreview();
      if (this.canSubmitWizard()) {
        this.previewWizardRule();
      }
    }
  }

  canSubmitWizard(): boolean {
    const text = this.buildRuleTextFromWizard();
    return Boolean(text && text.includes('->') && this.factSheetId != null);
  }

  previewWizardRule(): void {
    if (this.factSheetId == null) return;
    const ruleText = this.buildRuleTextFromWizard();
    if (!ruleText) {
      this.wizardError = 'Please enter at least one IF condition and a THEN conclusion predicate.';
      return;
    }
    this.wizardPreviewLoading = true;
    this.wizardError = '';
    this.rulesService.previewRule(this.factSheetId, {
      mode: this.wizardMode,
      ruleText,
      weight: this.wizardMode === 'PROBABILISTIC' ? this.wizardWeight : null
    }).pipe(takeUntil(this.destroy$)).subscribe({
      next: (res) => {
        this.wizardPreview = res;
        this.wizardPreviewLoading = false;
        if (!res.valid && res.error) {
          this.wizardError = res.error;
        }
      },
      error: (err) => {
        this.wizardPreviewLoading = false;
        this.wizardError = err?.error?.error || err?.message || 'Preview failed.';
      }
    });
  }

  saveWizardRule(): void {
    if (this.factSheetId == null) return;
    const ruleText = this.buildRuleTextFromWizard();
    if (!ruleText) {
      this.wizardError = 'Please complete the IF condition and THEN conclusion.';
      return;
    }
    this.wizardSaving = true;
    this.wizardError = '';
    this.rulesService.createRule(this.factSheetId, {
      name: this.wizardName.trim() || undefined,
      description: this.wizardDescription.trim() || undefined,
      mode: this.wizardMode,
      ruleText,
      weight: this.wizardMode === 'PROBABILISTIC' ? this.wizardWeight : null,
      runEntailment: this.wizardMode !== 'PROBABILISTIC',
      runProbabilistic: this.wizardRunProbabilisticOnSave || this.wizardMode === 'PROBABILISTIC'
    }).pipe(takeUntil(this.destroy$)).subscribe({
      next: (resp) => {
        this.wizardSaving = false;
        this.wizardOpen = false;
        if (resp?.entailment && resp.entailment.rulesEvaluated > 0) {
          this.latestEntailment = resp.entailment;
          this.latestEntailmentIncludedPsl = Boolean(resp.pslRegroundTriggered);
        }
        const derivedMsg = resp?.entailment?.factsDerived
          ? ` — entailed ${resp.entailment.factsDerived} true fact(s)`
          : '';
        this.snackBar.open(`Rule saved${derivedMsg}`, 'OK', { duration: 4000 });
        this.refresh();
      },
      error: (err) => {
        this.wizardSaving = false;
        this.wizardError = err?.error?.error || err?.message || 'Could not save rule.';
      }
    });
  }

  deleteCustomRule(rule: RuleDto, event: Event): void {
    event.stopPropagation();
    if (this.factSheetId == null || !rule.id) return;
    this.deletingId = rule.id;
    this.rulesService.deleteRule(this.factSheetId, rule.id)
      .pipe(takeUntil(this.destroy$))
      .subscribe({
        next: () => {
          this.deletingId = null;
          this.snackBar.open(`Deleted rule "${rule.name || rule.ruleText}"`, 'OK', { duration: 3000 });
          this.refresh();
        },
        error: (err) => {
          this.deletingId = null;
          this.error('Failed to delete rule', err);
        }
      });
  }

  runEntailmentNow(includeProbabilistic: boolean): void {
    if (this.factSheetId == null) return;
    this.entailing = true;
    this.rulesService.runEntailment(this.factSheetId, includeProbabilistic)
      .pipe(takeUntil(this.destroy$))
      .subscribe({
        next: (resp) => {
          this.entailing = false;
          this.latestEntailment = resp.entailment;
          this.latestEntailmentIncludedPsl = Boolean(resp.pslRegroundTriggered);
          const count = resp.entailment?.factsDerived ?? 0;
          const pslMsg = resp.pslRegroundTriggered ? ' + PSL cascade updated' : '';
          this.snackBar.open(
            `Deductive entailment complete: ${count} fact(s) derived${pslMsg}`,
            'OK',
            { duration: 4500 }
          );
          this.refresh();
        },
        error: (err) => {
          this.entailing = false;
          this.error('Entailment failed', err);
        }
      });
  }

  // ── Filter & Row helpers ───────────────────────────────────────────────────

  onKindFilterChange(): void {
    this.expandedIndices.clear();
    this.applyFilter();
  }

  toggleExpand(index: number): void {
    if (this.expandedIndices.has(index)) {
      this.expandedIndices.delete(index);
    } else {
      this.expandedIndices.add(index);
    }
  }

  isExpanded(index: number): boolean {
    return this.expandedIndices.has(index);
  }

  /**
   * Normalize a rule's weight to 0..1 for the progress bar.
   * Hard rules (infinite weight) are capped at 1.0.
   */
  weightBarPct(rule: RuleDto): number {
    if (rule.hard || !isFinite(rule.weight)) return 1.0;
    if (this.maxWeight <= 0) return 0;
    return Math.min(rule.weight / this.maxWeight, 1.0);
  }

  /** Count rules of a given kind in allRules. */
  countByKind(kind: string): number {
    return this.allRules.filter(r => r.kind === kind).length;
  }

  /** CSS class for the kind badge. */
  kindClass(kind: string): string {
    switch (kind) {
      case 'CUSTOM_FOL': return 'badge-fol-true';
      case 'CUSTOM_PSL': return 'badge-custom-psl';
      case 'ONTOLOGY':   return 'badge-ontology';
      case 'FILE_PSL':   return 'badge-file';
      default:           return 'badge-psl';
    }
  }

  /** Human-readable label for a kind tag. */
  kindLabel(kind: string): string {
    switch (kind) {
      case 'CUSTOM_FOL': return 'True FOL';
      case 'CUSTOM_PSL': return 'Custom Prob';
      case 'ONTOLOGY':   return 'Ontology';
      case 'FILE_PSL':   return 'File';
      default:           return 'PSL';
    }
  }

  modeLabel(mode?: FolRuleMode | null): string {
    switch (mode) {
      case 'ENTAILMENT_AND_PSL': return 'True: Deductive Entailment + Hard PSL';
      case 'ENTAILMENT_ONLY':    return 'True: Deductive Entailment Only';
      case 'PROBABILISTIC':      return 'Probabilistic (Weighted PSL)';
      default:                   return 'Soft PSL';
    }
  }

  /** Tooltip text explaining the origin of a rule kind. */
  kindTooltip(kind: string): string {
    switch (kind) {
      case 'CUSTOM_FOL':
        return 'User-authored First-Order Logic rule treated as TRUE — runs normal deductive forward-chaining entailment and (unless deductive-only) is enforced as a hard ∞ constraint alongside PSL rules.';
      case 'CUSTOM_PSL':
        return 'User-authored probabilistic soft-logic rule — applied with your chosen weight inside PSL MAP inference in addition to auto-generated rules.';
      case 'ONTOLOGY':
        return 'Ontology rule — derived from the bound ontology\'s DOMAIN/RANGE axioms (e.g. a typing rule asserting the subject of works_at is a Person). Generated at the ontology rule weight.';
      case 'FILE_PSL':
        return 'File rule — hand-authored in a project .psl file. Use these to encode domain knowledge the auto-generator cannot infer.';
      default:
        return 'PSL rule — auto-generated each cascade from the FactStore. One soft propagation rule per observed predicate, starting at the default weight and then weight-learned online.';
    }
  }

  private loadDiscoveredPredicates(): void {
    const byName = new Map<string, DiscoveredPredicateOption>();

    if (this.kbGrounding && this.factSheetId != null && typeof this.kbGrounding.listPredicates === 'function') {
      this.kbGrounding.listPredicates(this.factSheetId)
        .pipe(takeUntil(this.destroy$))
        .subscribe({
          next: (resp: any) => {
            const list = Array.isArray(resp) ? resp : (resp?.predicates || []);
            for (const p of list) {
              const name = (p.name || '').trim();
              if (!name || name.startsWith('derived_')) continue;
              const arity: 1 | 2 = p.arity === 1 ? 1 : 2;
              byName.set(name, { name, arity, count: p.count || 0, source: 'kb' });
            }
            this.discoveredPredicates = Array.from(byName.values())
              .sort((a, b) => b.count - a.count || a.name.localeCompare(b.name));
          },
          error: () => { /* best-effort discovery */ }
        });
    }

    if (this.graphCatalog) {
      this.graphCatalog.snapshot$
        .pipe(takeUntil(this.destroy$))
        .subscribe(snap => {
          if (!snap) return;
          for (const p of snap.predicates || []) {
            const norm = this.sanitizePredicate(p.name);
            if (norm && !norm.startsWith('derived_') && !byName.has(norm)) {
              const arity: 1 | 2 = p.arity === 1 ? 1 : 2;
              byName.set(norm, { name: norm, arity, count: p.count || 0, source: 'relation' });
            }
          }
          for (const et of snap.entityTypes || []) {
            const norm = `has_type_${this.sanitizePredicate(et.type)}`;
            if (norm !== 'has_type_' && !byName.has(norm)) {
              byName.set(norm, { name: norm, arity: 1, count: et.count || 0, source: 'type' });
            }
          }
          this.discoveredPredicates = Array.from(byName.values())
            .sort((a, b) => b.count - a.count || a.name.localeCompare(b.name));
        });
      this.graphCatalog.load(this.factSheetId);
    }
  }

  private sanitizePredicate(raw: string): string {
    return (raw || '')
      .trim()
      .toLowerCase()
      .replace(/[^a-z0-9_]+/g, '_')
      .replace(/^_+|_+$/g, '');
  }

  private normalizeTerm(raw: string): string {
    const t = (raw || '').trim();
    if (!t) return 'X';
    if (t.startsWith('?')) {
      const rest = t.slice(1);
      return rest ? rest.charAt(0).toUpperCase() + rest.slice(1) : 'X';
    }
    return t;
  }

  private applyFilter(): void {
    if (this.kindFilter === 'ALL') {
      this.filteredRules = [...this.allRules];
    } else {
      this.filteredRules = this.allRules.filter(r => r.kind === this.kindFilter);
    }
  }

  private computeMaxWeight(rules: RuleDto[]): number {
    let max = 1.0;
    for (const r of rules) {
      if (isFinite(r.weight) && r.weight > max) {
        max = r.weight;
      }
    }
    return max;
  }

  private error(prefix: string, err: any): void {
    const msg = err?.error?.error || err?.error?.message || err?.message || 'unknown error';
    this.snackBar.open(`${prefix}: ${msg}`, 'Dismiss', { duration: 5000 });
  }
}
