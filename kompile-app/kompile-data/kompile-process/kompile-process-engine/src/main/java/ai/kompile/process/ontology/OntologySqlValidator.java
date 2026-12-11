/*
 *   Copyright 2025 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ai.kompile.process.ontology;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Deterministic SQL validator grounded in an {@link OntologySchema}.
 *
 * <p>Checks:
 * <ol>
 *   <li>Basic SQL query structure ({@code SELECT ... FROM ...}, balanced parentheses, read-only guard
 *       rejecting DDL/DML mutations);</li>
 *   <li>Table and column existence against the ontology's entity types ({@code physicalTableRef} or
 *       name/aliases) and fields ({@code profile.physicalColumnRef} or name), returning closest-name
 *       suggestions for unknown identifiers;</li>
 *   <li>Aggregate join-fanout guard: flags {@code SUM}/{@code COUNT}/{@code AVG} queries joining on a
 *       column whose {@link FieldProfile} proves non-uniqueness ({@code unique == false} or
 *       {@code distinctRatio < 0.95} and not a primary key).</li>
 * </ol>
 */
public final class OntologySqlValidator {

    private static final Pattern MUTATING_KEYWORD = Pattern.compile(
            "(?i)^\\s*(INSERT|UPDATE|DELETE|DROP|ALTER|TRUNCATE|CREATE|MERGE|GRANT|REVOKE)\\b");
    private static final Pattern SELECT_START = Pattern.compile("(?i)^\\s*(WITH\\b|SELECT\\b)");
    private static final Pattern FROM_CLAUSE = Pattern.compile("(?i)\\bFROM\\s+");
    private static final Pattern TABLE_REF = Pattern.compile(
            "(?i)\\b(?:FROM|JOIN)\\s+([A-Za-z_][A-Za-z0-9_$.]*)(?:\\s+(?:AS\\s+)?([A-Za-z_][A-Za-z0-9_]*))?");
    private static final Pattern QUALIFIED_COL = Pattern.compile(
            "\\b([A-Za-z_][A-Za-z0-9_]*)\\.([A-Za-z_][A-Za-z0-9_]*)\\b");
    private static final Pattern JOIN_ON = Pattern.compile(
            "(?i)\\bJOIN\\s+([A-Za-z_][A-Za-z0-9_$.]*)(?:\\s+(?:AS\\s+)?([A-Za-z_][A-Za-z0-9_]*))?"
                    + "\\s+ON\\s+([A-Za-z_][A-Za-z0-9_]*)\\.([A-Za-z_][A-Za-z0-9_]*)\\s*=\\s*"
                    + "([A-Za-z_][A-Za-z0-9_]*)\\.([A-Za-z_][A-Za-z0-9_]*)");
    private static final Pattern AGGREGATE_FN = Pattern.compile(
            "(?i)\\b(SUM|COUNT|AVG|MIN|MAX)\\s*\\(");
    private static final Set<String> SQL_KEYWORDS = Set.of(
            "ON", "WHERE", "GROUP", "ORDER", "HAVING", "LIMIT", "OFFSET", "UNION",
            "INNER", "LEFT", "RIGHT", "FULL", "OUTER", "CROSS", "JOIN", "SET", "VALUES", "AS");

    private OntologySqlValidator() {}

    public enum IssueSeverity {
        ERROR,
        WARNING
    }

    public enum IssueCode {
        EMPTY_EXPRESSION,
        SYNTAX_ERROR,
        MUTATION_NOT_ALLOWED,
        UNKNOWN_TABLE,
        UNKNOWN_COLUMN,
        FANOUT_RISK
    }

    public record ValidationIssue(
            IssueCode code,
            IssueSeverity severity,
            String message,
            String identifier,
            String suggestion
    ) {}

    public record SqlValidationResult(
            boolean valid,
            boolean syntaxError,
            List<String> referencedTables,
            List<String> referencedColumns,
            List<ValidationIssue> issues
    ) {}

    public static SqlValidationResult validate(OntologySchema schema, String sql) {
        return validate(schema, sql, true);
    }

    public static SqlValidationResult validate(OntologySchema schema, String sql, boolean requireSelectQuery) {
        List<ValidationIssue> issues = new ArrayList<>();
        List<String> referencedTables = new ArrayList<>();
        List<String> referencedColumns = new ArrayList<>();

        if (sql == null || sql.isBlank()) {
            issues.add(new ValidationIssue(IssueCode.EMPTY_EXPRESSION, IssueSeverity.ERROR,
                    "SQL expression must not be blank.", null, null));
            return new SqlValidationResult(false, true, referencedTables, referencedColumns, issues);
        }

        String cleaned = stripCommentsAndStrings(sql).trim();
        if (MUTATING_KEYWORD.matcher(cleaned).find()) {
            issues.add(new ValidationIssue(IssueCode.MUTATION_NOT_ALLOWED, IssueSeverity.ERROR,
                    "Only read-only SELECT queries are permitted.", null, null));
            return new SqlValidationResult(false, true, referencedTables, referencedColumns, issues);
        }
        if (!hasBalancedParentheses(cleaned)) {
            issues.add(new ValidationIssue(IssueCode.SYNTAX_ERROR, IssueSeverity.ERROR,
                    "Unbalanced parentheses in SQL expression.", null, null));
            return new SqlValidationResult(false, true, referencedTables, referencedColumns, issues);
        }
        if (requireSelectQuery) {
            if (!SELECT_START.matcher(cleaned).find() || !FROM_CLAUSE.matcher(cleaned).find()) {
                issues.add(new ValidationIssue(IssueCode.SYNTAX_ERROR, IssueSeverity.ERROR,
                        "SQL attribute must be a full query (SELECT ... FROM ...) over catalog tables; bare expressions are rejected.",
                        null, "SELECT <expression> FROM <table>"));
                return new SqlValidationResult(false, true, referencedTables, referencedColumns, issues);
            }
        }

        CatalogIndex catalog = CatalogIndex.from(schema);
        Map<String, EntityTypeDefinition> aliasToEntity = new LinkedHashMap<>();
        Set<String> tableSet = new LinkedHashSet<>();

        Matcher tableMatcher = TABLE_REF.matcher(cleaned);
        while (tableMatcher.find()) {
            String rawTable = tableMatcher.group(1);
            String alias = tableMatcher.group(2);
            if (alias != null && SQL_KEYWORDS.contains(alias.toUpperCase(Locale.ROOT))) {
                alias = null;
            }
            tableSet.add(rawTable);
            EntityTypeDefinition resolved = catalog.resolveTable(rawTable);
            if (resolved == null) {
                if (!catalog.isEmpty()) {
                    String suggestion = closestMatch(rawTable, catalog.allTableNames());
                    issues.add(new ValidationIssue(
                            IssueCode.UNKNOWN_TABLE,
                            IssueSeverity.ERROR,
                            "Unknown table '" + rawTable + "' in ontology catalog."
                                    + (suggestion != null ? " Did you mean '" + suggestion + "'?" : ""),
                            rawTable,
                            suggestion));
                }
            } else {
                aliasToEntity.put(rawTable.toLowerCase(Locale.ROOT), resolved);
                String shortName = lastSegment(rawTable).toLowerCase(Locale.ROOT);
                aliasToEntity.put(shortName, resolved);
                if (alias != null && !alias.isBlank()) {
                    aliasToEntity.put(alias.toLowerCase(Locale.ROOT), resolved);
                }
            }
        }
        referencedTables.addAll(tableSet);

        Set<String> colSet = new LinkedHashSet<>();
        Matcher colMatcher = QUALIFIED_COL.matcher(cleaned);
        while (colMatcher.find()) {
            String qualifier = colMatcher.group(1);
            String colName = colMatcher.group(2);
            String qualKey = qualifier.toLowerCase(Locale.ROOT);
            // Skip schema.table references that already matched as a table
            if (tableSet.stream().anyMatch(t -> t.equalsIgnoreCase(qualifier + "." + colName))) {
                continue;
            }
            colSet.add(qualifier + "." + colName);
            EntityTypeDefinition entity = aliasToEntity.get(qualKey);
            if (entity != null) {
                FieldDefinition field = catalog.resolveField(entity, colName);
                if (field == null && entity.getFields() != null && !entity.getFields().isEmpty()) {
                    String suggestion = closestMatch(colName, catalog.fieldNames(entity));
                    issues.add(new ValidationIssue(
                            IssueCode.UNKNOWN_COLUMN,
                            IssueSeverity.ERROR,
                            "Unknown column '" + colName + "' on '" + entity.getName() + "'."
                                    + (suggestion != null ? " Did you mean '" + suggestion + "'?" : ""),
                            qualifier + "." + colName,
                            suggestion));
                }
            }
        }
        referencedColumns.addAll(colSet);

        // Fanout check: aggregate + JOIN on non-unique key column
        if (AGGREGATE_FN.matcher(cleaned).find()) {
            Matcher joinMatcher = JOIN_ON.matcher(cleaned);
            while (joinMatcher.find()) {
                String leftAlias = joinMatcher.group(3);
                String leftCol = joinMatcher.group(4);
                String rightAlias = joinMatcher.group(5);
                String rightCol = joinMatcher.group(6);

                EntityTypeDefinition leftEntity = aliasToEntity.get(leftAlias.toLowerCase(Locale.ROOT));
                EntityTypeDefinition rightEntity = aliasToEntity.get(rightAlias.toLowerCase(Locale.ROOT));
                FieldDefinition leftField = leftEntity != null ? catalog.resolveField(leftEntity, leftCol) : null;
                FieldDefinition rightField = rightEntity != null ? catalog.resolveField(rightEntity, rightCol) : null;

                boolean leftNonUnique = isKnownNonUnique(leftField);
                boolean rightNonUnique = isKnownNonUnique(rightField);
                if (leftNonUnique && rightNonUnique) {
                    issues.add(new ValidationIssue(
                            IssueCode.FANOUT_RISK,
                            IssueSeverity.WARNING,
                            "Aggregate join between non-unique keys " + leftAlias + "." + leftCol
                                    + " and " + rightAlias + "." + rightCol
                                    + " may cause row fanout and inflate aggregate totals.",
                            leftAlias + "." + leftCol + "=" + rightAlias + "." + rightCol,
                            "Pre-aggregate one side in a CTE or join on a unique/primary key."));
                }
            }
        }

        boolean hasError = issues.stream().anyMatch(i -> i.severity() == IssueSeverity.ERROR);
        boolean hasSyntax = issues.stream().anyMatch(i ->
                i.code() == IssueCode.SYNTAX_ERROR
                        || i.code() == IssueCode.EMPTY_EXPRESSION
                        || i.code() == IssueCode.MUTATION_NOT_ALLOWED);
        return new SqlValidationResult(!hasError, hasSyntax, referencedTables, referencedColumns, issues);
    }

    private static boolean isKnownNonUnique(FieldDefinition field) {
        if (field == null || field.isPrimaryKey()) {
            return false;
        }
        FieldProfile profile = field.getProfile();
        if (profile == null) {
            return false;
        }
        if (Boolean.FALSE.equals(profile.getUnique())) {
            return true;
        }
        return profile.getDistinctRatio() != null && profile.getDistinctRatio() < 0.95d;
    }

    private static String stripCommentsAndStrings(String sql) {
        String noBlockComments = sql.replaceAll("/\\*[\\s\\S]*?\\*/", " ");
        String noLineComments = noBlockComments.replaceAll("--[^\\r\\n]*", " ");
        return noLineComments.replaceAll("'(?:''|[^'])*'", "''");
    }

    private static boolean hasBalancedParentheses(String sql) {
        int depth = 0;
        for (int i = 0; i < sql.length(); i++) {
            char c = sql.charAt(i);
            if (c == '(') depth++;
            else if (c == ')') {
                depth--;
                if (depth < 0) return false;
            }
        }
        return depth == 0;
    }

    private static String lastSegment(String ref) {
        int dot = ref.lastIndexOf('.');
        return dot >= 0 ? ref.substring(dot + 1) : ref;
    }

    private static String closestMatch(String needle, Set<String> candidates) {
        if (needle == null || candidates == null || candidates.isEmpty()) {
            return null;
        }
        String target = needle.toLowerCase(Locale.ROOT);
        String best = null;
        int bestDist = Integer.MAX_VALUE;
        for (String candidate : candidates) {
            int d = levenshtein(target, candidate.toLowerCase(Locale.ROOT));
            if (d < bestDist) {
                bestDist = d;
                best = candidate;
            }
        }
        int threshold = Math.max(2, target.length() / 2);
        return bestDist <= threshold ? best : null;
    }

    private static int levenshtein(String a, String b) {
        int[][] dp = new int[a.length() + 1][b.length() + 1];
        for (int i = 0; i <= a.length(); i++) dp[i][0] = i;
        for (int j = 0; j <= b.length(); j++) dp[0][j] = j;
        for (int i = 1; i <= a.length(); i++) {
            for (int j = 1; j <= b.length(); j++) {
                int cost = a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1;
                dp[i][j] = Math.min(Math.min(dp[i - 1][j] + 1, dp[i][j - 1] + 1), dp[i - 1][j - 1] + cost);
            }
        }
        return dp[a.length()][b.length()];
    }

    private static final class CatalogIndex {
        private final Map<String, EntityTypeDefinition> byTableKey = new LinkedHashMap<>();
        private final Set<String> displayNames = new LinkedHashSet<>();

        static CatalogIndex from(OntologySchema schema) {
            CatalogIndex idx = new CatalogIndex();
            if (schema == null || schema.getEntityTypes() == null) {
                return idx;
            }
            for (EntityTypeDefinition et : schema.getEntityTypes()) {
                if (et == null) continue;
                if (et.getPhysicalTableRef() != null && !et.getPhysicalTableRef().isBlank()) {
                    String ref = et.getPhysicalTableRef().trim();
                    idx.register(ref, et);
                    idx.register(lastSegment(ref), et);
                }
                if (et.getName() != null && !et.getName().isBlank()) {
                    idx.register(et.getName().trim(), et);
                    idx.register(toSnakeCase(et.getName().trim()), et);
                }
                if (et.getAliases() != null) {
                    for (String alias : et.getAliases()) {
                        if (alias != null && !alias.isBlank()) {
                            idx.register(alias.trim(), et);
                        }
                    }
                }
            }
            return idx;
        }

        private void register(String key, EntityTypeDefinition et) {
            byTableKey.putIfAbsent(key.toLowerCase(Locale.ROOT), et);
            displayNames.add(key);
        }

        boolean isEmpty() {
            return byTableKey.isEmpty();
        }

        Set<String> allTableNames() {
            return displayNames;
        }

        EntityTypeDefinition resolveTable(String raw) {
            if (raw == null) return null;
            EntityTypeDefinition direct = byTableKey.get(raw.toLowerCase(Locale.ROOT));
            if (direct != null) return direct;
            return byTableKey.get(lastSegment(raw).toLowerCase(Locale.ROOT));
        }

        FieldDefinition resolveField(EntityTypeDefinition entity, String colName) {
            if (entity == null || entity.getFields() == null || colName == null) return null;
            String needle = colName.toLowerCase(Locale.ROOT);
            for (FieldDefinition f : entity.getFields()) {
                if (f == null) continue;
                if (f.getName() != null && f.getName().equalsIgnoreCase(needle)) {
                    return f;
                }
                if (f.getProfile() != null && f.getProfile().getPhysicalColumnRef() != null) {
                    String colRef = f.getProfile().getPhysicalColumnRef();
                    if (colRef.equalsIgnoreCase(needle) || lastSegment(colRef).equalsIgnoreCase(needle)) {
                        return f;
                    }
                }
            }
            return null;
        }

        Set<String> fieldNames(EntityTypeDefinition entity) {
            Set<String> names = new LinkedHashSet<>();
            if (entity.getFields() != null) {
                for (FieldDefinition f : entity.getFields()) {
                    if (f == null) continue;
                    if (f.getProfile() != null && f.getProfile().getPhysicalColumnRef() != null) {
                        names.add(lastSegment(f.getProfile().getPhysicalColumnRef()));
                    }
                    if (f.getName() != null) {
                        names.add(f.getName());
                    }
                }
            }
            return names;
        }

        private static String toSnakeCase(String name) {
            return name.replaceAll("([a-z0-9])([A-Z])", "$1_$2")
                    .replaceAll("[\\s-]+", "_")
                    .toLowerCase(Locale.ROOT);
        }
    }
}
