/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.knowledgegraph.reasoning;

import ai.kompile.graph.reasoning.fol.Fact;
import ai.kompile.graph.reasoning.fol.FactStore;
import ai.kompile.graph.reasoning.fol.InMemoryInferredFactStore;
import ai.kompile.graph.reasoning.fol.InferredFact;
import ai.kompile.graph.reasoning.fol.InferredFactStore;
import ai.kompile.graph.reasoning.fol.grounding.RecursiveQueryEngine.DatalogRule;
import ai.kompile.graph.reasoning.fol.grounding.RecursiveQueryEngine.RuleAtom;
import ai.kompile.graph.reasoning.fol.materialization.FolDatalogAdapter;
import ai.kompile.graph.reasoning.fol.materialization.ForwardChainingMaterializer;
import ai.kompile.graph.reasoning.fol.materialization.ForwardChainingMaterializer.MaterializationResult;
import ai.kompile.graph.reasoning.psl.PslAtom;
import ai.kompile.graph.reasoning.psl.PslProgram;
import ai.kompile.graph.reasoning.psl.PslRule;
import ai.kompile.graph.reasoning.psl.Term;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Manages user-authored First-Order Logic (FOL) rules per fact sheet with dual semantics:
 * <ul>
 *   <li>{@link RuleMode#ENTAILMENT_AND_PSL} — treated as strictly <b>true</b>: executes normal
 *       deductive forward-chaining entailment via {@link ForwardChainingMaterializer} <em>and</em>
 *       injects the rule as a hard ({@code ∞}) constraint into the PSL program in addition to
 *       existing soft PSL rules.</li>
 *   <li>{@link RuleMode#ENTAILMENT_ONLY} — executes normal deductive forward-chaining entailment
 *       only (derives crisp true facts without modifying the PSL program).</li>
 *   <li>{@link RuleMode#PROBABILISTIC} — injects a weighted soft rule ({@code weight: body -> head ^2})
 *       into the PSL program in addition to existing PSL rules.</li>
 * </ul>
 *
 * <p>Rules are persisted per fact sheet as JSON under {@code <rulesDir>/custom-fol-rules-<fsId>.json}
 * so they survive restarts across both project workspaces and standalone server runs.</p>
 */
@Slf4j
@Service
public class CustomFolRuleService {

    /** Matches Datalog-style ?Var tokens inside raw rule input so both ?X and X work seamlessly. */
    private static final Pattern QUESTION_VAR = Pattern.compile("\\?([A-Za-z_][A-Za-z0-9_]*)");

    private static final int MAX_SAMPLE_FACTS = 30;
    private static final double DEFAULT_PROB_WEIGHT = 1.0;

    private final ObjectMapper mapper = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    private final ConcurrentHashMap<Long, CopyOnWriteArrayList<CustomFolRule>> rulesByFactSheet =
            new ConcurrentHashMap<>();
    private final Set<Long> loadedFactSheets = ConcurrentHashMap.newKeySet();

    @Nullable
    @Value("${kompile.data.dir:#{null}}")
    String dataDir;

    /** Optional explicit storage directory override (primarily for isolated unit tests). */
    @Nullable
    Path rulesDirOverride;

    public CustomFolRuleService() {
    }

    /** Convenience constructor for unit tests using a temporary directory. */
    public CustomFolRuleService(Path rulesDirOverride) {
        this.rulesDirOverride = rulesDirOverride;
    }

    // ─── Domain Models ──────────────────────────────────────────────────────────

    public enum RuleMode {
        /** Strictly true: runs normal deductive entailment AND adds as a hard constraint in PSL. */
        ENTAILMENT_AND_PSL,
        /** Strictly true deductive entailment only (forward chaining to fixpoint). */
        ENTAILMENT_ONLY,
        /** Weighted probabilistic rule added alongside existing soft PSL rules. */
        PROBABILISTIC;

        public boolean runsDeductiveEntailment() {
            return this == ENTAILMENT_AND_PSL || this == ENTAILMENT_ONLY;
        }

        public boolean injectsIntoPsl() {
            return this == ENTAILMENT_AND_PSL || this == PROBABILISTIC;
        }

        public boolean isHardConstraint() {
            return this != PROBABILISTIC;
        }

        public static RuleMode parseOrDefault(@Nullable String raw) {
            if (raw == null || raw.isBlank()) {
                return ENTAILMENT_AND_PSL;
            }
            try {
                return RuleMode.valueOf(raw.trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException ignored) {
                return ENTAILMENT_AND_PSL;
            }
        }
    }

    public record CustomFolRule(
            String id,
            String name,
            String description,
            RuleMode mode,
            String ruleText,
            double weight,
            boolean hard,
            boolean enabled,
            String createdAt
    ) {
    }

    public record DerivedFactPreview(
            String atomKey,
            double value,
            double confidence,
            List<String> supportingFacts,
            List<String> supportingRules
    ) {
    }

    public record EntailmentSummary(
            int rulesEvaluated,
            int factsDerived,
            int roundsCompleted,
            boolean complete,
            long elapsedMs,
            List<DerivedFactPreview> derivedFacts,
            List<String> warnings
    ) {
        public static EntailmentSummary empty() {
            return new EntailmentSummary(0, 0, 0, true, 0L, List.of(), List.of());
        }
    }

    public record RulePreviewResult(
            boolean valid,
            @Nullable String error,
            String canonicalRuleText,
            boolean hard,
            double weight,
            boolean datalogEntailable,
            @Nullable String datalogNote,
            EntailmentSummary previewEntailment
    ) {
    }

    // ─── CRUD ───────────────────────────────────────────────────────────────────

    public List<CustomFolRule> listRules(long factSheetId) {
        ensureLoaded(factSheetId);
        List<CustomFolRule> list = rulesByFactSheet.get(factSheetId);
        return list == null ? List.of() : List.copyOf(list);
    }

    public CustomFolRule addRule(long factSheetId,
                                 @Nullable String name,
                                 @Nullable String description,
                                 RuleMode mode,
                                 String rawRuleText,
                                 @Nullable Double requestedWeight) {
        ensureLoaded(factSheetId);
        PslRule parsed = parseAndNormalize(rawRuleText, mode, requestedWeight);
        String canonical = parsed.toString();

        String cleanName = (name != null && !name.isBlank())
                ? name.trim()
                : defaultNameFor(parsed);
        String cleanDesc = description != null ? description.trim() : "";

        CustomFolRule rule = new CustomFolRule(
                UUID.randomUUID().toString(),
                cleanName,
                cleanDesc,
                mode,
                canonical,
                parsed.weight(),
                parsed.hard(),
                true,
                Instant.now().toString()
        );

        CopyOnWriteArrayList<CustomFolRule> list =
                rulesByFactSheet.computeIfAbsent(factSheetId, k -> new CopyOnWriteArrayList<>());
        list.add(rule);
        persist(factSheetId, list);
        log.info("CustomFolRuleService: added {} rule '{}' (mode={}, hard={}) for factSheet={}",
                rule.id(), rule.name(), rule.mode(), rule.hard(), factSheetId);
        return rule;
    }

    public boolean deleteRule(long factSheetId, String ruleId) {
        if (ruleId == null || ruleId.isBlank()) return false;
        ensureLoaded(factSheetId);
        CopyOnWriteArrayList<CustomFolRule> list = rulesByFactSheet.get(factSheetId);
        if (list == null) return false;
        boolean removed = list.removeIf(r -> ruleId.equals(r.id()));
        if (removed) {
            persist(factSheetId, list);
            log.info("CustomFolRuleService: deleted rule {} for factSheet={}", ruleId, factSheetId);
        }
        return removed;
    }

    // ─── Rule Parsing & Normalization ───────────────────────────────────────────

    /**
     * Normalize user input (supporting both {@code ?X} and {@code X} variables) and enforce the
     * chosen {@link RuleMode}:
     * <ul>
     *   <li>{@code ENTAILMENT_AND_PSL} / {@code ENTAILMENT_ONLY} → hard constraint ({@code hard=true})</li>
     *   <li>{@code PROBABILISTIC} → finite positive weight, squared hinge ({@code ^2})</li>
     * </ul>
     */
    public PslRule parseAndNormalize(String rawRuleText, RuleMode mode, @Nullable Double requestedWeight) {
        if (rawRuleText == null || rawRuleText.isBlank()) {
            throw new IllegalArgumentException("Rule text must not be empty");
        }
        String normalized = normalizeVariablesForPsl(rawRuleText.trim());
        PslRule parsed = PslRule.parse(normalized);

        if (parsed.head().isEmpty()) {
            throw new IllegalArgumentException("Rule must include a conclusion (head) after '->'");
        }

        if (mode.isHardConstraint()) {
            return new PslRule(Double.POSITIVE_INFINITY, true, true,
                    parsed.body(), parsed.head(), parsed.distinct());
        } else {
            double w = requestedWeight != null && Double.isFinite(requestedWeight) && requestedWeight > 0.0
                    ? requestedWeight
                    : (Double.isFinite(parsed.weight()) && parsed.weight() > 0.0
                        ? parsed.weight() : DEFAULT_PROB_WEIGHT);
            return new PslRule(w, false, true, parsed.body(), parsed.head(), parsed.distinct());
        }
    }

    /** Convert {@code ?x} / {@code ?X} tokens to uppercase-leading PSL variables ({@code X}). */
    public static String normalizeVariablesForPsl(String raw) {
        Matcher m = QUESTION_VAR.matcher(raw);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String varName = m.group(1);
            String upperFirst = Character.toUpperCase(varName.charAt(0)) + varName.substring(1);
            m.appendReplacement(sb, Matcher.quoteReplacement(upperFirst));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    /**
     * Convert a single-head Horn {@link PslRule} into a {@link DatalogRule} for normal deductive
     * forward-chaining entailment.
     *
     * <p>Rules with multiple disjunctive head literals, negated head literals, or head variables
     * not bound by any positive body literal (unsafe Datalog rules) return {@link Optional#empty()}
     * with a diagnostic note when inspected via {@link #checkDatalogCompatibility(PslRule)}.</p>
     */
    public static Optional<DatalogRule> toDatalogRule(PslRule rule) {
        if (rule == null || rule.head().size() != 1 || rule.body().isEmpty()) {
            return Optional.empty();
        }
        PslAtom head = rule.head().get(0);
        if (head.negated()) {
            return Optional.empty();
        }

        List<RuleAtom> bodyAtoms = new ArrayList<>(rule.body().size());
        Set<String> positiveBodyVars = new LinkedHashSet<>();
        for (PslAtom b : rule.body()) {
            List<String> args = toDatalogArgs(b.args());
            if (!b.negated()) {
                for (String a : args) {
                    if (a.startsWith("?")) positiveBodyVars.add(a);
                }
            }
            bodyAtoms.add(new RuleAtom(b.predicate(), args, b.negated()));
        }

        List<String> headArgs = toDatalogArgs(head.args());
        for (String ha : headArgs) {
            if (ha.startsWith("?") && !positiveBodyVars.contains(ha)) {
                return Optional.empty();
            }
        }
        return Optional.of(new DatalogRule(head.predicate(), headArgs, bodyAtoms));
    }

    @Nullable
    public static String checkDatalogCompatibility(PslRule rule) {
        if (rule.head().size() != 1) {
            return "Normal deductive entailment requires a single conclusion atom (disjunctive heads run in PSL only).";
        }
        if (rule.head().get(0).negated()) {
            return "Normal deductive entailment requires a positive conclusion atom (negated heads run in PSL only).";
        }
        if (rule.body().isEmpty()) {
            return "Add at least one IF condition for forward-chaining entailment.";
        }
        Set<String> positiveBodyVars = new LinkedHashSet<>();
        for (PslAtom b : rule.body()) {
            if (!b.negated()) {
                for (Term t : b.args()) {
                    if (t.variable()) positiveBodyVars.add(t.name());
                }
            }
        }
        for (Term t : rule.head().get(0).args()) {
            if (t.variable() && !positiveBodyVars.contains(t.name())) {
                return "Conclusion variable '" + t.name()
                        + "' must appear in at least one positive IF condition for deductive entailment.";
            }
        }
        return null;
    }

    private static List<String> toDatalogArgs(List<Term> terms) {
        List<String> out = new ArrayList<>(terms.size());
        for (Term t : terms) {
            out.add(t.variable() ? ("?" + t.name()) : t.name());
        }
        return out;
    }

    // ─── PSL Injection (In Addition to Existing PSL Rules) ──────────────────────

    /**
     * Inject all enabled custom FOL rules for {@code factSheetId} into {@code program}
     * <em>in addition to</em> whatever soft PSL / ontology rules are already present.
     *
     * <p>Rules with {@link RuleMode#ENTAILMENT_AND_PSL} are added as hard ({@code true})
     * constraints; rules with {@link RuleMode#PROBABILISTIC} are added as weighted soft rules.
     * Any head predicate target atoms over already-observed constants referenced by the body
     * predicates are registered so MAP inference can assign truth values to derived conclusions.</p>
     *
     * @return number of custom rules injected into {@code program}
     */
    public int injectIntoPslProgram(long factSheetId, PslProgram program) {
        List<CustomFolRule> rules = listRules(factSheetId);
        int added = 0;
        for (CustomFolRule rule : rules) {
            if (!rule.enabled() || !rule.mode().injectsIntoPsl()) continue;
            try {
                PslRule parsed = parseAndNormalize(rule.ruleText(), rule.mode(), rule.weight());
                program.addRule(parsed);
                added++;
            } catch (Exception e) {
                log.warn("CustomFolRuleService: skipping unparseable rule '{}' on factSheet={} — {}",
                        rule.name(), factSheetId, e.getMessage());
            }
        }
        if (added > 0) {
            log.debug("CustomFolRuleService: injected {} custom FOL/PSL rule(s) into PSL program for factSheet={}",
                    added, factSheetId);
        }
        return added;
    }

    // ─── Normal Deductive FOL Entailment ────────────────────────────────────────

    /**
     * Run normal deductive forward-chaining entailment for all enabled deductive rules on
     * {@code factSheetId}. Derived facts are materialized into {@code inferredStore} with
     * {@code FOL_ENTAILMENT/DEDUCTIVE} provenance and optionally asserted back into
     * {@code factStore} so downstream PSL/verify/query calls treat them as true facts.
     */
    public EntailmentSummary runDeductiveEntailment(long factSheetId,
                                                    FactStore factStore,
                                                    InferredFactStore inferredStore,
                                                    boolean assertIntoFactStore) {
        long t0 = System.currentTimeMillis();
        List<CustomFolRule> rules = listRules(factSheetId);
        List<DatalogRule> datalogRules = new ArrayList<>();
        List<String> warnings = new ArrayList<>();

        for (CustomFolRule r : rules) {
            if (!r.enabled() || !r.mode().runsDeductiveEntailment()) continue;
            try {
                PslRule parsed = parseAndNormalize(r.ruleText(), r.mode(), r.weight());
                Optional<DatalogRule> dl = toDatalogRule(parsed);
                if (dl.isPresent()) {
                    datalogRules.add(dl.get());
                } else {
                    String note = checkDatalogCompatibility(parsed);
                    warnings.add("Rule '" + r.name() + "' skipped for deductive entailment: "
                            + (note != null ? note : "not Horn-compatible"));
                }
            } catch (Exception e) {
                warnings.add("Rule '" + r.name() + "' failed to parse: " + e.getMessage());
            }
        }

        if (datalogRules.isEmpty() || factStore.isEmpty()) {
            return new EntailmentSummary(datalogRules.size(), 0, 0, true,
                    System.currentTimeMillis() - t0, List.of(), warnings);
        }

        InMemoryInferredFactStore runSink = new InMemoryInferredFactStore();
        ForwardChainingMaterializer materializer = new ForwardChainingMaterializer();
        // Crisp 1.0 uniform annotator for normal deductive entailment ("treated as true").
        MaterializationResult result = materializer.materialize(
                factStore, datalogRules, runSink, FolDatalogAdapter.uniformViterbiAnnotator());

        List<InferredFact> derived = new ArrayList<>(runSink.allLatest());
        if (!derived.isEmpty()) {
            inferredStore.storeAll(derived);
            if (assertIntoFactStore) {
                for (InferredFact fact : derived) {
                    if (factStore.factFor(fact.atomKey()).isEmpty()) {
                        factStore.assertFact(Fact.observed(
                                fact.atomKey(),
                                "fol_entailment:" + factSheetId));
                    }
                }
            }
        }

        List<DerivedFactPreview> samples = derived.stream()
                .limit(MAX_SAMPLE_FACTS)
                .map(f -> new DerivedFactPreview(
                        f.atomKey(),
                        f.value(),
                        f.confidence(),
                        f.supportingFactKeys() != null ? f.supportingFactKeys() : List.of(),
                        f.supportingRuleIds() != null ? f.supportingRuleIds() : List.of()))
                .toList();

        long elapsed = System.currentTimeMillis() - t0;
        log.info("CustomFolRuleService: deductive entailment on factSheet={} evaluated {} rule(s), derived {} fact(s) in {}ms",
                factSheetId, datalogRules.size(), result.derivedFactCount(), elapsed);

        return new EntailmentSummary(
                datalogRules.size(),
                result.derivedFactCount(),
                result.roundsCompleted(),
                result.reachedFixpoint(),
                elapsed,
                samples,
                warnings);
    }

    /**
     * Dry-run preview of a single candidate rule from the Wizard against the current {@code FactStore}
     * without persisting the rule or mutating any stores.
     */
    public RulePreviewResult previewRule(FactStore factStore,
                                         RuleMode mode,
                                         String rawRuleText,
                                         @Nullable Double requestedWeight) {
        PslRule parsed;
        try {
            parsed = parseAndNormalize(rawRuleText, mode, requestedWeight);
        } catch (Exception e) {
            return new RulePreviewResult(false, e.getMessage(), "", mode.isHardConstraint(),
                    requestedWeight != null ? requestedWeight : DEFAULT_PROB_WEIGHT,
                    false, e.getMessage(), EntailmentSummary.empty());
        }

        Optional<DatalogRule> dl = toDatalogRule(parsed);
        String dlNote = checkDatalogCompatibility(parsed);
        EntailmentSummary summary = EntailmentSummary.empty();

        if (dl.isPresent() && !factStore.isEmpty()) {
            long t0 = System.currentTimeMillis();
            InMemoryInferredFactStore scratch = new InMemoryInferredFactStore();
            ForwardChainingMaterializer materializer = new ForwardChainingMaterializer();
            MaterializationResult res = materializer.materialize(
                    factStore,
                    List.of(dl.get()),
                    scratch,
                    mode.isHardConstraint()
                            ? FolDatalogAdapter.uniformViterbiAnnotator()
                            : FolDatalogAdapter.factValueAnnotator(factStore));
            List<DerivedFactPreview> samples = scratch.allLatest().stream()
                    .limit(MAX_SAMPLE_FACTS)
                    .map(f -> new DerivedFactPreview(
                            f.atomKey(),
                            f.value(),
                            f.confidence(),
                            f.supportingFactKeys() != null ? f.supportingFactKeys() : List.of(),
                            f.supportingRuleIds() != null ? f.supportingRuleIds() : List.of()))
                    .toList();
            summary = new EntailmentSummary(
                    1, res.derivedFactCount(), res.roundsCompleted(), res.reachedFixpoint(),
                    System.currentTimeMillis() - t0, samples, List.of());
        }

        return new RulePreviewResult(
                true,
                null,
                parsed.toString(),
                parsed.hard(),
                parsed.weight(),
                dl.isPresent(),
                dlNote,
                summary);
    }

    // ─── Persistence ────────────────────────────────────────────────────────────

    private void ensureLoaded(long factSheetId) {
        if (!loadedFactSheets.add(factSheetId)) {
            return;
        }
        Path file = storageFile(factSheetId);
        if (!Files.isRegularFile(file)) {
            return;
        }
        try {
            String json = Files.readString(file, StandardCharsets.UTF_8);
            List<CustomFolRule> loaded = mapper.readValue(json, new TypeReference<>() {});
            if (loaded != null && !loaded.isEmpty()) {
                rulesByFactSheet.computeIfAbsent(factSheetId, k -> new CopyOnWriteArrayList<>())
                        .addAll(loaded);
                log.info("CustomFolRuleService: loaded {} persisted rule(s) for factSheet={} from {}",
                        loaded.size(), factSheetId, file);
            }
        } catch (Exception e) {
            log.warn("CustomFolRuleService: could not load persisted rules from {} — {}",
                    file, e.getMessage());
        }
    }

    private void persist(long factSheetId, List<CustomFolRule> rules) {
        Path file = storageFile(factSheetId);
        try {
            Files.createDirectories(file.getParent());
            String json = mapper.writeValueAsString(rules == null ? Collections.emptyList() : rules);
            Files.writeString(file, json, StandardCharsets.UTF_8);
        } catch (IOException e) {
            log.warn("CustomFolRuleService: could not persist rules to {} — {}", file, e.getMessage());
        }
    }

    private Path storageFile(long factSheetId) {
        Path dir;
        if (rulesDirOverride != null) {
            dir = rulesDirOverride;
        } else if (dataDir != null && !dataDir.isBlank()) {
            dir = Path.of(dataDir, "rules");
        } else {
            dir = Path.of(System.getProperty("user.home", "."), ".kompile", "data", "rules");
        }
        return dir.resolve("custom-fol-rules-fs-" + factSheetId + ".json");
    }

    private static String defaultNameFor(PslRule rule) {
        String headPred = rule.head().isEmpty() ? "rule" : rule.head().get(0).predicate();
        if (rule.body().isEmpty()) {
            return "Assert " + headPred;
        }
        String bodyPred = rule.body().get(0).predicate();
        return bodyPred + " -> " + headPred;
    }
}
