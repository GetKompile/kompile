/*
 * Copyright 2026 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.usage;

import ai.kompile.cli.main.chat.TokenUsageJournal;
import ai.kompile.cli.main.chat.TokenUsageJournal.Entry;
import ai.kompile.cli.main.chat.config.ModelPriceCatalog;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * One name per model in usage reports. A request is journaled under the name it asked for until the
 * provider names the model that served it ({@code opus}, Claude Code's {@code default}); once it
 * does, the entry carries the served model and keeps the asked-for name as
 * {@link TokenUsageJournal.Detail#requestedModel()}. Those pairs are the evidence: an entry recorded
 * only under a name some other entry asked for takes the model that served that name closest in
 * time (an alias moves to a new model when the vendor ships one). A context-window suffix
 * ({@code claude-opus-5-5[1m]}) is the same model. Nothing is assumed about names no evidence covers.
 */
final class ModelAliases {
    private static final Pattern VARIANT = Pattern.compile("\\[[^\\]]*\\]$");

    private record Served(Instant at, String model) { }

    /** Time-ordered sightings of one alias, for O(log n) nearest-in-time lookup without allocations. */
    private static final class Timeline {
        private final long[] millis;
        private final String[] models;

        private Timeline(long[] millis, String[] models) {
            this.millis = millis;
            this.models = models;
        }

        static Timeline of(List<Served> entries) {
            entries.sort(Comparator.comparing(Served::at));
            long[] times = new long[entries.size()];
            String[] names = new String[entries.size()];
            int count = 0;
            for (Served entry : entries) {
                long at = entry.at().toEpochMilli();
                if (count > 0 && times[count - 1] == at) continue;
                times[count] = at;
                names[count] = entry.model();
                count++;
            }
            return new Timeline(count == times.length ? times : Arrays.copyOf(times, count),
                    count == names.length ? names : Arrays.copyOf(names, count));
        }

        String nearest(Instant at) {
            long target = at.toEpochMilli();
            int index = Arrays.binarySearch(millis, target);
            if (index >= 0) return models[index];
            int after = -(index + 1);
            if (after == 0) return models[0];
            if (after >= millis.length) return models[millis.length - 1];
            long gapBefore = target - millis[after - 1];
            long gapAfter = millis[after] - target;
            return gapBefore <= gapAfter ? models[after - 1] : models[after];
        }
    }

    private final Map<String, Timeline> byAlias;
    private final ModelPriceCatalog catalog;

    private ModelAliases(Map<String, Timeline> byAlias, ModelPriceCatalog catalog) {
        this.byAlias = byAlias;
        this.catalog = catalog;
    }

    /** The aliases {@code sources} give evidence for (lists may overlap: a repeat only repeats evidence). */
    @SafeVarargs
    static ModelAliases learn(ModelPriceCatalog catalog, List<Entry>... sources) {
        Map<String, List<Served>> raw = new HashMap<>();
        for (List<Entry> source : sources) {
            if (source == null) continue;
            for (Entry entry : source) {
                String asked = entry.detail() == null ? null : entry.detail().requestedModel();
                if (asked == null || entry.model() == null) continue;
                raw.computeIfAbsent(key(entry.provider(), asked), k -> new ArrayList<>())
                        .add(new Served(entry.at(), base(entry.model())));
            }
        }
        Map<String, Timeline> byAlias = new HashMap<>(raw.size() * 2);
        raw.forEach((k, list) -> byAlias.put(k, Timeline.of(list)));
        return new ModelAliases(byAlias, catalog);
    }

    /** {@code entries} under one name per model, priced again when the new name has a price the old lacked. */
    List<Entry> apply(List<Entry> entries) {
        List<Entry> out = null;
        for (int i = 0; i < entries.size(); i++) {
            Entry entry = entries.get(i);
            String name = canonical(entry);
            if (name == null || name.equals(entry.model())) {
                if (out != null) out.add(entry);
                continue;
            }
            if (out == null) out = new ArrayList<>(entries.subList(0, i));
            Entry renamed = entry.withModel(name);
            out.add(renamed.costUsd() == null && catalog != null ? TokenUsageJournal.priced(renamed, catalog) : renamed);
        }
        return out == null ? entries : out;
    }

    TokenUsageJournal.Scan apply(TokenUsageJournal.Scan scan) {
        List<Entry> entries = apply(scan.entries());
        return entries == scan.entries() ? scan
                : new TokenUsageJournal.Scan(entries, scan.sessionFiles(), scan.unreadableFiles(), scan.malformedLines());
    }

    /** The name {@code entry} is reported under; its own model when no evidence says otherwise. */
    String canonical(Entry entry) {
        String model = entry.model();
        if (model == null) return null;
        // An entry that names what served it is already canonical, bar its variant suffix.
        boolean served = entry.detail() != null && entry.detail().requestedModel() != null;
        Timeline seen = served ? null : byAlias.get(key(entry.provider(), model));
        return seen == null ? base(model) : seen.nearest(entry.at());
    }

    /** {@code model} without its context-window variant ({@code [1m]}). */
    static String base(String model) {
        if (model == null) return null;
        String stripped = VARIANT.matcher(model.strip()).replaceFirst("").strip();
        return stripped.isEmpty() ? model : stripped;
    }

    private static String key(String provider, String model) {
        return (provider == null ? "" : provider) + "\u0000" + model;
    }
}
