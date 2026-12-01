/*
 *   Copyright 2025 Kompile Inc.
 *
 *   Licensed under the Apache License, Version 2.0 (the "License");
 *   you may not use this file except in compliance with the License.
 *   You may obtain a copy of the License at
 *
 *       http://www.apache.org/licenses/LICENSE-2.0
 *
 *   Unless required by applicable law or agreed to in writing, software
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *   WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *   See the License for the specific language governing permissions and
 *   limitations under the License.
 */

package ai.kompile.cli.main.usage;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.main.chat.TokenUsageJournal;
import ai.kompile.cli.main.chat.config.ModelPriceCatalog;
import ai.kompile.cli.main.chat.config.ModelPriceCatalog.Rates;
import ai.kompile.cli.main.chat.config.ModelPriceCatalog.RuleView;
import picocli.CommandLine;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Callable;
import java.util.regex.Pattern;

/**
 * {@code kompile usage prices}: the active price table in match order (the user's file first,
 * then the shipped table), the cache-write lifetime assumed per recording source, and where
 * the user's overrides live. {@code --check} names the rule that prices one provider and model.
 */
@CommandLine.Command(
        name = "prices",
        description = "Show the active model price table, or the rule that prices one provider and model",
        mixinStandardHelpOptions = true
)
public class UsagePricesCommand implements Callable<Integer> {

    /** The sources Kompile records under, whose cache-write lifetime defaults are worth showing. */
    static final String[] SOURCES = {TokenUsageJournal.Detail.SOURCE_KOMPILE, "import:claude-code", "otel:claude-code"};

    /** Which price a request gets ({@link TokenUsageJournal#priced}). */
    static final String PRECEDENCE = "A request no rule matches takes the charge its harness reported for it"
            + " (OpenCode, Claude Code telemetry), else stays unpriced; where both exist, /cost compares them.\n";

    @CommandLine.Option(names = "--check", arity = "2", paramLabel = "<provider> <model>",
            description = "Show the rule that prices this provider and model")
    private String[] check;

    @Override
    public Integer call() {
        ModelPriceCatalog catalog = ModelPriceCatalog.shared();
        Path userFile = KompileHome.configDirectory().toPath().resolve(ModelPriceCatalog.USER_FILE);
        String out = check == null
                ? render(catalog, catalog.rules(), userFile)
                : check(catalog, catalog.rules(), check[0], check[1]);
        System.out.print(out);
        return 0;
    }

    /** The full table: version, override file, rules in match order, and default cache-write lifetimes. */
    static String render(ModelPriceCatalog catalog, List<RuleView> rules, Path userFile) {
        StringBuilder text = new StringBuilder("Model price table · version ").append(catalog.version()).append('\n');
        boolean present = Files.isRegularFile(userFile);
        text.append("User overrides: ").append(userFile).append(present ? "" : " (absent: shipped prices only)").append('\n');
        if (rules.isEmpty()) {
            return text.append("No rules loaded: every request is unpriced until a price table is present.\n").toString();
        }
        text.append("\nRules, first match wins (user rules, then shipped)\n");
        String format = "  %3s %-8s %-14s %-26s %9s %9s %9s %9s %10s  %s\n";
        text.append(String.format(Locale.ROOT, format, "#", "SOURCE", "PROVIDER", "MODEL", "INPUT", "CACHE W5", "CACHE W1",
                "CACHE R", "OUTPUT", "LONG CONTEXT"));
        int number = 1;
        for (RuleView rule : rules) {
            Rates rates = rule.rates();
            text.append(String.format(Locale.ROOT, format, number++, rule.source(), rule.provider(), rule.model(),
                    rate(rates.input()), rate(rates.cacheWrite5m()), rate(rates.cacheWrite1h()), rate(rates.cacheRead()),
                    rate(rates.output()), longContext(rule)));
        }
        text.append("Rates are USD per million tokens.\n");
        text.append(PRECEDENCE);
        text.append("\nCache-write lifetime assumed when a provider does not report it\n");
        for (String source : SOURCES) {
            text.append(String.format(Locale.ROOT, "  %-22s %s\n", source, catalog.defaultCacheWriteTtl(source)));
        }
        text.append(String.format(Locale.ROOT, "  %-22s %s\n", "any other source", catalog.defaultCacheWriteTtl("")));
        text.append("\nAdd or override rules in ").append(userFile)
                .append(" (\"schemaVersion\": 1, \"rules\": [...]); `kompile usage prices --check <provider> <model>` shows the match.\n");
        return text.toString();
    }

    /** The first rule that prices {@code provider}/{@code model}, or a note that none does. */
    static String check(ModelPriceCatalog catalog, List<RuleView> rules, String provider, String model) {
        for (RuleView rule : rules) {
            if (matches(rule.provider(), provider) && matches(rule.model(), model)) {
                Rates rates = rule.rates();
                return "Matched the " + rule.source() + " rule for " + provider + " / " + model + "\n"
                        + "  provider " + rule.provider() + " · model " + rule.model() + "\n"
                        + "  input " + rate(rates.input()) + " · cache write 5m " + rate(rates.cacheWrite5m())
                        + " · cache write 1h " + rate(rates.cacheWrite1h()) + " · cache read " + rate(rates.cacheRead())
                        + " · output " + rate(rates.output()) + "   (USD per million tokens)\n"
                        + "  long context: " + longContext(rule) + "\n"
                        + "Price version " + catalog.version() + "\n";
            }
        }
        return "No rule matches " + provider + " / " + model + ": its requests are unpriced (never $0)"
                + " unless their harness reports a charge.\n"
                + "Add a rule for it in " + KompileHome.configDirectory().toPath().resolve(ModelPriceCatalog.USER_FILE) + "\n";
    }

    /** The same glob semantics as the catalog: {@code *} and {@code ?}, case-insensitive, whole value. */
    static boolean matches(String glob, String value) {
        String candidate = value == null ? "" : value.strip().toLowerCase(Locale.ROOT);
        if (candidate.isEmpty()) return false;
        StringBuilder regex = new StringBuilder();
        for (char c : glob.strip().toLowerCase(Locale.ROOT).toCharArray()) {
            if (c == '*') regex.append(".*");
            else if (c == '?') regex.append('.');
            else regex.append(Pattern.quote(String.valueOf(c)));
        }
        return Pattern.compile(regex.toString()).matcher(candidate).matches();
    }

    private static String longContext(RuleView rule) {
        if (rule.longContext() == null || rule.longContextThreshold() <= 0) return "-";
        return "over " + String.format(Locale.ROOT, "%,d", rule.longContextThreshold()) + " prompt tokens: input "
                + rate(rule.longContext().input()) + " · output " + rate(rule.longContext().output());
    }

    private static String rate(double value) {
        return BigDecimal.valueOf(value).stripTrailingZeros().toPlainString();
    }
}
