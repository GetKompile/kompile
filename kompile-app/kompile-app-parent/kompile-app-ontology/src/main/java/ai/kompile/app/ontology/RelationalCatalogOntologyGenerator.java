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

package ai.kompile.app.ontology;

import ai.kompile.process.ontology.Cardinality;
import ai.kompile.process.ontology.CertificationMetadata;
import ai.kompile.process.ontology.EntityClassification;
import ai.kompile.process.ontology.EntityTypeDefinition;
import ai.kompile.process.ontology.FieldDefinition;
import ai.kompile.process.ontology.FieldProfile;
import ai.kompile.process.ontology.FieldType;
import ai.kompile.process.ontology.JoinEvidence;
import ai.kompile.process.ontology.MetricDefinition;
import ai.kompile.process.ontology.OntologySchema;
import ai.kompile.process.ontology.RelationshipTypeDefinition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Generates an {@link OntologySchema} draft directly from a live relational/JDBC database.
 *
 * <p>Performs schema extraction (tables, views, columns, primary keys, declared foreign keys),
 * bounded data profiling (distinct ratio, uniqueness >= 0.95, all-null detection, low-cardinality
 * enum probing, date format detection, PII tagging), term-family grouping for prefixed schema
 * copies, junction/bridge-table detection, and data-verified semantic foreign-key inference.</p>
 */
@Service
public class RelationalCatalogOntologyGenerator {

    private static final Logger log = LoggerFactory.getLogger(RelationalCatalogOntologyGenerator.class);

    private static final double UNIQUENESS_THRESHOLD = 0.95d;
    private static final int MAX_SAMPLE_VALUES_STORED = 8;
    private static final int MAX_ENUM_DISTINCT = 20;
    private static final double MAX_ENUM_DISTINCT_RATIO = 0.25d;

    private static final Pattern EMAIL_VALUE = Pattern.compile("^[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}$");
    private static final Pattern SSN_VALUE = Pattern.compile("^\\d{3}-\\d{2}-\\d{4}$");
    private static final Pattern PHONE_VALUE = Pattern.compile("^[+]?[(]?[0-9]{1,4}[)]?[-\\s./0-9]{7,15}$");
    private static final Pattern IP_VALUE = Pattern.compile("^(?:\\d{1,3}\\.){3}\\d{1,3}$");
    private static final Pattern ISO_DATE = Pattern.compile("^\\d{4}-\\d{2}-\\d{2}$");
    private static final Pattern ISO_DATETIME = Pattern.compile("^\\d{4}-\\d{2}-\\d{2}[T ]\\d{2}:\\d{2}:\\d{2}.*$");
    private static final Pattern US_DATE = Pattern.compile("^\\d{2}/\\d{2}/\\d{4}$");
    private static final Pattern COPY_PREFIX = Pattern.compile("(?i)^(OLD|NEW|TMP|TEMP|BAK|BACKUP|ARCHIVE|STG|STAGING|PROD|V\\d+)_(.+)$");

    public record DeriveSqlRequest(
            String jdbcUrl,
            String username,
            String password,
            String driverClass,
            String ontologyName,
            List<String> schemaAllowlist,
            String tableAllowRegex,
            String tableDenyRegex,
            Integer sampleLimit,
            Boolean profileData,
            Boolean detectPii,
            Boolean inferSemanticFks,
            Boolean verifySemanticFkJoins
    ) {}

    public record SqlDerivationResult(
            OntologySchema draft,
            String databaseProduct,
            int tablesProfiled,
            int columnsProfiled,
            int piiColumnsDetected,
            int declaredFks,
            int inferredFksVerified,
            int junctionTablesDetected,
            List<String> warnings
    ) {}

    public SqlDerivationResult generate(DeriveSqlRequest request) throws SQLException {
        if (request == null || isBlank(request.jdbcUrl())) {
            throw new IllegalArgumentException("jdbcUrl is required");
        }
        if (!isBlank(request.driverClass())) {
            try {
                Class.forName(request.driverClass().trim());
            } catch (ClassNotFoundException e) {
                throw new IllegalArgumentException("JDBC driver not found: " + request.driverClass(), e);
            }
        }

        int sampleLimit = request.sampleLimit() != null
                ? Math.max(1, Math.min(request.sampleLimit(), 5000)) : 1000;
        boolean profileData = request.profileData() == null || request.profileData();
        boolean detectPii = request.detectPii() == null || request.detectPii();
        boolean inferSemanticFks = request.inferSemanticFks() == null || request.inferSemanticFks();
        boolean verifyJoins = request.verifySemanticFkJoins() == null || request.verifySemanticFkJoins();

        Pattern allowRx = !isBlank(request.tableAllowRegex()) ? Pattern.compile(request.tableAllowRegex()) : null;
        Pattern denyRx = !isBlank(request.tableDenyRegex()) ? Pattern.compile(request.tableDenyRegex()) : null;
        Set<String> allowedSchemas = new LinkedHashSet<>();
        if (request.schemaAllowlist() != null) {
            for (String s : request.schemaAllowlist()) {
                if (!isBlank(s)) allowedSchemas.add(s.trim().toLowerCase(Locale.ROOT));
            }
        }

        List<String> warnings = new ArrayList<>();
        try (Connection conn = openConnection(request)) {
            try {
                conn.setReadOnly(true);
            } catch (SQLException ignored) {
                // Some JDBC drivers (e.g., SQLite in-memory) do not support changing read-only after open.
            }

            DatabaseMetaData meta = conn.getMetaData();
            String dbProduct = safeString(meta.getDatabaseProductName(), "SQL");
            String ontName = !isBlank(request.ontologyName())
                    ? request.ontologyName().trim()
                    : dbProduct + " Ontology";

            List<TableMeta> tables = discoverTables(meta, allowedSchemas, allowRx, denyRx);
            if (tables.isEmpty()) {
                warnings.add("No matching tables discovered for the supplied JDBC connection and scope filters.");
            }

            int totalCols = 0;
            int piiCount = 0;
            int junctionCount = 0;

            Map<String, TableMeta> tableByFullName = new LinkedHashMap<>();
            Map<String, TableMeta> tableBySimpleLower = new LinkedHashMap<>();
            for (TableMeta t : tables) {
                tableByFullName.put(t.fullName.toLowerCase(Locale.ROOT), t);
                tableBySimpleLower.putIfAbsent(t.tableName.toLowerCase(Locale.ROOT), t);
            }

            // Detect term families (prefixed copies such as OLD_ORDERS / NEW_ORDERS)
            assignTermFamilies(tables);

            List<EntityTypeDefinition> entities = new ArrayList<>();
            for (TableMeta t : tables) {
                if (profileData) {
                    profileTable(conn, t, sampleLimit, detectPii, warnings);
                }
                totalCols += t.columns.size();
                for (ColumnMeta c : t.columns) {
                    if (Boolean.TRUE.equals(c.pii)) piiCount++;
                }
                t.junction = isJunctionTable(t);
                if (t.junction) junctionCount++;
                entities.add(toEntityType(t));
            }

            // Declared foreign keys -> relationships
            List<RelationshipTypeDefinition> relationships = new ArrayList<>();
            Set<String> linkedSourceCols = new LinkedHashSet<>();
            int declaredFks = 0;
            for (TableMeta t : tables) {
                for (DeclaredFk fk : t.declaredFks) {
                    TableMeta target = tableByFullName.get(fk.targetFullName.toLowerCase(Locale.ROOT));
                    if (target == null) {
                        target = tableBySimpleLower.get(fk.targetTable.toLowerCase(Locale.ROOT));
                    }
                    if (target == null) continue;
                    String srcColRef = t.fullName + "." + fk.sourceColumn;
                    String tgtColRef = target.fullName + "." + fk.targetColumn;
                    linkedSourceCols.add(srcColRef.toLowerCase(Locale.ROOT));
                    declaredFks++;
                    relationships.add(RelationshipTypeDefinition.builder()
                            .type(relationNameForFk(fk.sourceColumn, target.entityName))
                            .sourceEntityType(t.entityName)
                            .targetEntityType(target.entityName)
                            .cardinality(Cardinality.MANY_TO_ONE)
                            .description("Declared foreign key " + srcColRef + " -> " + tgtColRef)
                            .certification(CertificationMetadata.generated())
                            .joinEvidence(JoinEvidence.builder()
                                    .method(JoinEvidence.JoinDiscoveryMethod.DECLARED)
                                    .sourceColumn(srcColRef)
                                    .targetColumn(tgtColRef)
                                    .joinVerified(true)
                                    .containment(1.0d)
                                    .useInJoinPaths(true)
                                    .junctionTable(t.junction)
                                    .rationale("Declared database foreign key constraint.")
                                    .build())
                            .build());
                }
            }

            // Semantic foreign-key inference + live join verification
            int inferredVerified = 0;
            if (inferSemanticFks) {
                for (TableMeta src : tables) {
                    for (ColumnMeta col : src.columns) {
                        String srcColRef = src.fullName + "." + col.name;
                        if (linkedSourceCols.contains(srcColRef.toLowerCase(Locale.ROOT))) continue;
                        if (col.primaryKey && src.primaryKeys.size() == 1) continue;
                        if (!looksLikeFkColumn(col.name)) continue;

                        TableMeta target = findCandidateTarget(src, col, tables);
                        if (target == null) continue;
                        ColumnMeta targetPk = findPrimaryKeyColumn(target);
                        if (targetPk == null) continue;

                        boolean verified = !verifyJoins;
                        Double containment = null;
                        if (verifyJoins) {
                            JoinVerificationResult vr = verifySemanticJoin(conn, src, col, target, targetPk, warnings);
                            verified = vr.joinReturnsRow;
                            containment = vr.containment;
                        }
                        if (!verified) continue;

                        linkedSourceCols.add(srcColRef.toLowerCase(Locale.ROOT));
                        inferredVerified++;
                        String tgtColRef = target.fullName + "." + targetPk.name;
                        relationships.add(RelationshipTypeDefinition.builder()
                                .type(relationNameForFk(col.name, target.entityName))
                                .sourceEntityType(src.entityName)
                                .targetEntityType(target.entityName)
                                .cardinality(Cardinality.MANY_TO_ONE)
                                .description("Inferred semantic foreign key " + srcColRef + " -> " + tgtColRef)
                                .certification(CertificationMetadata.generated())
                                .joinEvidence(JoinEvidence.builder()
                                        .method(verifyJoins
                                                ? JoinEvidence.JoinDiscoveryMethod.VALUE_CONFIRMED
                                                : JoinEvidence.JoinDiscoveryMethod.LLM_PICK)
                                        .sourceColumn(srcColRef)
                                        .targetColumn(tgtColRef)
                                        .joinVerified(verifyJoins ? Boolean.TRUE : null)
                                        .containment(containment)
                                        .useInJoinPaths(true)
                                        .junctionTable(src.junction)
                                        .rationale(verifyJoins
                                                ? "Column name match confirmed by live SQL join."
                                                : "Column name match (join verification disabled).")
                                        .build())
                                .build());
                    }
                }
            }

            // Bridge-table derived metrics & direct M:N relationship shortcuts
            List<MetricDefinition> metrics = new ArrayList<>();
            for (TableMeta t : tables) {
                if (!t.junction) continue;
                List<RelationshipTypeDefinition> outgoing = relationships.stream()
                        .filter(r -> t.entityName.equalsIgnoreCase(r.getSourceEntityType()))
                        .toList();
                if (outgoing.size() >= 2) {
                    RelationshipTypeDefinition a = outgoing.get(0);
                    RelationshipTypeDefinition b = outgoing.get(1);
                    String metricName = a.getTargetEntityType() + " " + b.getTargetEntityType() + " Count";
                    metrics.add(MetricDefinition.builder()
                            .id("bridge-" + t.tableName.toLowerCase(Locale.ROOT))
                            .name(metricName)
                            .entityType(a.getTargetEntityType())
                            .description("Bridge-table association count via " + t.fullName)
                            .expression("SELECT COUNT(*) AS link_count FROM " + t.fullName)
                            .dialect(MetricDefinition.MetricDialect.SQL)
                            .unit("count")
                            .grain(t.tableName.toLowerCase(Locale.ROOT))
                            .sourceBindings(List.of(
                                    a.getJoinEvidence() != null ? a.getJoinEvidence().getSourceColumn() : t.fullName,
                                    b.getJoinEvidence() != null ? b.getJoinEvidence().getSourceColumn() : t.fullName))
                            .source(MetricDefinition.MetricSource.BRIDGE)
                            .certification(CertificationMetadata.generated())
                            .build());
                }
            }

            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("derivedFrom", "jdbc-sql-catalog");
            metadata.put("databaseProduct", dbProduct);
            metadata.put("derivedAt", Instant.now().toString());
            metadata.put("tablesProfiled", tables.size());
            metadata.put("columnsProfiled", totalCols);
            metadata.put("piiColumnsDetected", piiCount);

            OntologySchema draft = OntologySchema.builder()
                    .name(ontName)
                    .version(1)
                    .updatedBy("sql-catalog-profiler")
                    .entityTypes(entities)
                    .relationshipTypes(relationships)
                    .metrics(metrics.isEmpty() ? null : metrics)
                    .metadata(metadata)
                    .build();

            return new SqlDerivationResult(
                    draft, dbProduct, tables.size(), totalCols, piiCount,
                    declaredFks, inferredVerified, junctionCount, warnings);
        }
    }

    private Connection openConnection(DeriveSqlRequest req) throws SQLException {
        if (!isBlank(req.username())) {
            return DriverManager.getConnection(req.jdbcUrl().trim(), req.username(), req.password());
        }
        return DriverManager.getConnection(req.jdbcUrl().trim());
    }

    private List<TableMeta> discoverTables(DatabaseMetaData meta,
                                           Set<String> allowedSchemas,
                                           Pattern allowRx,
                                           Pattern denyRx) throws SQLException {
        List<TableMeta> tables = new ArrayList<>();
        try (ResultSet rs = meta.getTables(null, null, "%", new String[]{"TABLE", "VIEW"})) {
            while (rs.next()) {
                String schema = rs.getString("TABLE_SCHEM");
                String tableName = rs.getString("TABLE_NAME");
                String tableType = rs.getString("TABLE_TYPE");
                if (isBlank(tableName) || tableName.toLowerCase(Locale.ROOT).startsWith("sqlite_")) {
                    continue;
                }
                if (!allowedSchemas.isEmpty()
                        && (schema == null || !allowedSchemas.contains(schema.toLowerCase(Locale.ROOT)))) {
                    continue;
                }
                if (denyRx != null && denyRx.matcher(tableName).find()) {
                    continue; // deny wins
                }
                if (allowRx != null && !allowRx.matcher(tableName).find()) {
                    continue;
                }

                TableMeta tm = new TableMeta();
                tm.schema = schema;
                tm.tableName = tableName;
                tm.tableType = tableType;
                tm.fullName = !isBlank(schema) ? schema + "." + tableName : tableName;
                tm.entityName = toPascalCase(tableName);

                // Primary keys
                try (ResultSet pkRs = meta.getPrimaryKeys(null, schema, tableName)) {
                    while (pkRs.next()) {
                        String pkCol = pkRs.getString("COLUMN_NAME");
                        if (!isBlank(pkCol)) tm.primaryKeys.add(pkCol);
                    }
                } catch (SQLException e) {
                    log.debug("getPrimaryKeys failed for {}: {}", tm.fullName, e.getMessage());
                }

                // Columns
                try (ResultSet colRs = meta.getColumns(null, schema, tableName, "%")) {
                    while (colRs.next()) {
                        ColumnMeta cm = new ColumnMeta();
                        cm.name = colRs.getString("COLUMN_NAME");
                        cm.sqlType = colRs.getInt("DATA_TYPE");
                        cm.typeName = colRs.getString("TYPE_NAME");
                        cm.nullable = colRs.getInt("NULLABLE") != DatabaseMetaData.columnNoNulls;
                        cm.remarks = colRs.getString("REMARKS");
                        cm.primaryKey = tm.primaryKeys.stream().anyMatch(pk -> pk.equalsIgnoreCase(cm.name));
                        tm.columns.add(cm);
                    }
                }

                // Declared foreign keys
                try (ResultSet fkRs = meta.getImportedKeys(null, schema, tableName)) {
                    while (fkRs.next()) {
                        String fkCol = fkRs.getString("FKCOLUMN_NAME");
                        String pkSchema = fkRs.getString("PKTABLE_SCHEM");
                        String pkTable = fkRs.getString("PKTABLE_NAME");
                        String pkCol = fkRs.getString("PKCOLUMN_NAME");
                        if (!isBlank(fkCol) && !isBlank(pkTable) && !isBlank(pkCol)) {
                            String targetFull = !isBlank(pkSchema) ? pkSchema + "." + pkTable : pkTable;
                            tm.declaredFks.add(new DeclaredFk(fkCol, pkTable, targetFull, pkCol));
                        }
                    }
                } catch (SQLException e) {
                    log.debug("getImportedKeys failed for {}: {}", tm.fullName, e.getMessage());
                }

                tables.add(tm);
            }
        }
        return tables;
    }

    private void profileTable(Connection conn, TableMeta table, int sampleLimit,
                              boolean detectPii, List<String> warnings) {
        if (table.columns.isEmpty()) return;
        String sql = "SELECT * FROM " + quoteTable(table);
        Map<String, List<Object>> samplesByCol = new LinkedHashMap<>();
        Map<String, Set<Object>> distinctByCol = new LinkedHashMap<>();
        Map<String, Integer> nonNullCountByCol = new LinkedHashMap<>();
        for (ColumnMeta c : table.columns) {
            samplesByCol.put(c.name, new ArrayList<>());
            distinctByCol.put(c.name, new LinkedHashSet<>());
            nonNullCountByCol.put(c.name, 0);
        }

        int rowCount = 0;
        try (Statement st = conn.createStatement()) {
            st.setMaxRows(sampleLimit);
            try (ResultSet rs = st.executeQuery(sql)) {
                while (rs.next()) {
                    rowCount++;
                    for (int i = 0; i < table.columns.size(); i++) {
                        ColumnMeta c = table.columns.get(i);
                        Object val = rs.getObject(i + 1);
                        if (val != null) {
                            nonNullCountByCol.merge(c.name, 1, Integer::sum);
                            Set<Object> distinct = distinctByCol.get(c.name);
                            distinct.add(val);
                            List<Object> samples = samplesByCol.get(c.name);
                            if (samples.size() < MAX_SAMPLE_VALUES_STORED && !samples.contains(val)) {
                                samples.add(val);
                            }
                        }
                    }
                }
            }
        } catch (SQLException e) {
            warnings.add("Profiling skipped for table " + table.fullName + ": " + e.getMessage());
            return;
        }

        for (ColumnMeta c : table.columns) {
            int nonNull = nonNullCountByCol.getOrDefault(c.name, 0);
            Set<Object> distinct = distinctByCol.getOrDefault(c.name, Set.of());
            List<Object> samples = samplesByCol.getOrDefault(c.name, List.of());

            if (rowCount > 0) {
                c.nullRatio = round3((double) (rowCount - nonNull) / rowCount);
                if (nonNull > 0) {
                    c.distinctRatio = round3((double) distinct.size() / nonNull);
                    c.unique = c.primaryKey || c.distinctRatio >= UNIQUENESS_THRESHOLD;
                    c.allNull = false;
                } else {
                    c.distinctRatio = 0.0;
                    c.unique = c.primaryKey;
                    c.allNull = checkColumnAllNull(conn, table, c);
                }
            } else {
                c.unique = c.primaryKey;
            }

            c.detectedDateFormat = detectDateFormat(samples);
            if (detectPii) {
                String piiCat = detectPiiCategory(c.name, samples);
                if (piiCat != null) {
                    c.pii = true;
                    c.piiCategory = piiCat;
                }
            }

            if (!Boolean.TRUE.equals(c.pii) && !Boolean.TRUE.equals(c.allNull)) {
                c.sampleValues = samples;
                if (nonNull >= 4 && distinct.size() >= 2 && distinct.size() <= MAX_ENUM_DISTINCT
                        && c.distinctRatio != null && c.distinctRatio <= MAX_ENUM_DISTINCT_RATIO
                        && mapFieldType(c) == FieldType.STRING) {
                    List<String> enums = new ArrayList<>();
                    for (Object v : distinct) enums.add(v.toString());
                    c.enumValues = enums;
                }
            }
        }
    }

    private boolean checkColumnAllNull(Connection conn, TableMeta table, ColumnMeta col) {
        String sql = "SELECT COUNT(" + quoteIdent(col.name) + ") FROM " + quoteTable(table);
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            if (rs.next()) {
                return rs.getLong(1) == 0L;
            }
        } catch (SQLException ignored) {
            return true;
        }
        return true;
    }

    private record JoinVerificationResult(boolean joinReturnsRow, Double containment) {}

    private JoinVerificationResult verifySemanticJoin(Connection conn, TableMeta src, ColumnMeta srcCol,
                                                      TableMeta tgt, ColumnMeta tgtPk, List<String> warnings) {
        String joinSql = "SELECT 1 FROM " + quoteTable(src) + " s JOIN " + quoteTable(tgt)
                + " t ON s." + quoteIdent(srcCol.name) + " = t." + quoteIdent(tgtPk.name);
        boolean matched = false;
        try (Statement st = conn.createStatement()) {
            st.setMaxRows(1);
            try (ResultSet rs = st.executeQuery(joinSql)) {
                matched = rs.next();
            }
        } catch (SQLException e) {
            warnings.add("Semantic FK join check failed for " + src.fullName + "." + srcCol.name
                    + " -> " + tgt.fullName + "." + tgtPk.name + ": " + e.getMessage());
            return new JoinVerificationResult(false, null);
        }
        if (!matched) {
            return new JoinVerificationResult(false, 0.0d);
        }
        // Estimate containment
        Double containment = null;
        String contSql = "SELECT COUNT(DISTINCT s." + quoteIdent(srcCol.name) + "), "
                + "COUNT(DISTINCT CASE WHEN t." + quoteIdent(tgtPk.name) + " IS NOT NULL THEN s."
                + quoteIdent(srcCol.name) + " END) "
                + "FROM " + quoteTable(src) + " s LEFT JOIN " + quoteTable(tgt) + " t "
                + "ON s." + quoteIdent(srcCol.name) + " = t." + quoteIdent(tgtPk.name)
                + " WHERE s." + quoteIdent(srcCol.name) + " IS NOT NULL";
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(contSql)) {
            if (rs.next()) {
                long total = rs.getLong(1);
                long hits = rs.getLong(2);
                if (total > 0) {
                    containment = round3((double) hits / total);
                }
            }
        } catch (SQLException ignored) {
            // Optional metric
        }
        return new JoinVerificationResult(true, containment);
    }

    private void assignTermFamilies(List<TableMeta> tables) {
        Map<String, List<TableMeta>> byStem = new LinkedHashMap<>();
        for (TableMeta t : tables) {
            var m = COPY_PREFIX.matcher(t.tableName);
            String stem = m.matches() ? m.group(2).toLowerCase(Locale.ROOT) : t.tableName.toLowerCase(Locale.ROOT);
            byStem.computeIfAbsent(stem, k -> new ArrayList<>()).add(t);
        }
        for (Map.Entry<String, List<TableMeta>> entry : byStem.entrySet()) {
            if (entry.getValue().size() > 1) {
                String family = toPascalCase(entry.getKey());
                for (TableMeta t : entry.getValue()) {
                    t.termFamily = family;
                }
            }
        }
    }

    private boolean isJunctionTable(TableMeta t) {
        if (t.columns.isEmpty()) return false;
        int fkLikeCols = 0;
        Set<String> declaredCols = new LinkedHashSet<>();
        for (DeclaredFk fk : t.declaredFks) {
            declaredCols.add(fk.sourceColumn.toLowerCase(Locale.ROOT));
        }
        for (ColumnMeta c : t.columns) {
            if (declaredCols.contains(c.name.toLowerCase(Locale.ROOT))
                    || (looksLikeFkColumn(c.name) && !(c.primaryKey && t.primaryKeys.size() == 1))) {
                fkLikeCols++;
            }
        }
        if (fkLikeCols < 2) return false;
        if (t.primaryKeys.size() >= 2 && declaredCols.containsAll(
                t.primaryKeys.stream().map(s -> s.toLowerCase(Locale.ROOT)).toList())) {
            return true;
        }
        return ((double) fkLikeCols / t.columns.size()) >= 0.5d;
    }

    private TableMeta findCandidateTarget(TableMeta src, ColumnMeta col, List<TableMeta> tables) {
        String colLower = col.name.toLowerCase(Locale.ROOT);
        String stem = colLower.replaceAll("(_id|_key|_code|id)$", "");
        if (stem.length() < 2) return null;

        String srcPrefix = extractCopyPrefix(src.tableName);
        TableMeta best = null;
        for (TableMeta cand : tables) {
            if (cand == src) continue;
            // Never point across different copy prefixes inside a term family (e.g., OLD_ -> NEW_)
            String candPrefix = extractCopyPrefix(cand.tableName);
            if (srcPrefix != null && candPrefix != null && !srcPrefix.equalsIgnoreCase(candPrefix)) {
                continue;
            }
            String tblStem = cand.tableName.toLowerCase(Locale.ROOT);
            var pm = COPY_PREFIX.matcher(tblStem);
            if (pm.matches()) tblStem = pm.group(2);
            if (tblStem.equals(stem) || tblStem.equals(stem + "s") || tblStem.equals(stem + "es")
                    || (stem.endsWith("y") && tblStem.equals(stem.substring(0, stem.length() - 1) + "ies"))) {
                best = cand;
                if (srcPrefix != null && srcPrefix.equalsIgnoreCase(candPrefix)) {
                    break;
                }
            }
        }
        return best;
    }

    private ColumnMeta findPrimaryKeyColumn(TableMeta table) {
        for (ColumnMeta c : table.columns) {
            if (c.primaryKey) return c;
        }
        for (ColumnMeta c : table.columns) {
            if (Boolean.TRUE.equals(c.unique)) return c;
        }
        return null;
    }

    private EntityTypeDefinition toEntityType(TableMeta t) {
        List<FieldDefinition> fields = new ArrayList<>();
        Map<String, DeclaredFk> fkByCol = new LinkedHashMap<>();
        for (DeclaredFk fk : t.declaredFks) {
            fkByCol.put(fk.sourceColumn.toLowerCase(Locale.ROOT), fk);
        }
        for (ColumnMeta c : t.columns) {
            DeclaredFk fk = fkByCol.get(c.name.toLowerCase(Locale.ROOT));
            FieldProfile profile = FieldProfile.builder()
                    .physicalColumnRef(t.fullName + "." + c.name)
                    .distinctRatio(c.distinctRatio)
                    .nullRatio(c.nullRatio)
                    .unique(c.unique)
                    .allNull(c.allNull)
                    .sampleValues(c.sampleValues)
                    .detectedDateFormat(c.detectedDateFormat)
                    .pii(c.pii)
                    .piiCategory(c.piiCategory)
                    .build();
            FieldType ft = c.enumValues != null && !c.enumValues.isEmpty()
                    ? FieldType.ENUM : mapFieldType(c);
            fields.add(FieldDefinition.builder()
                    .name(c.name)
                    .type(ft)
                    .primaryKey(c.primaryKey)
                    .required(!c.nullable)
                    .fkReference(fk != null ? fk.targetTable + "." + fk.targetColumn : null)
                    .enumValues(c.enumValues)
                    .description(!isBlank(c.remarks) ? c.remarks : defaultColumnDescription(t, c))
                    .certification(CertificationMetadata.generated())
                    .profile(profile)
                    .build());
        }
        return EntityTypeDefinition.builder()
                .name(t.entityName)
                .description("Derived from relational " + (t.tableType != null ? t.tableType.toLowerCase(Locale.ROOT) : "table")
                        + " " + t.fullName)
                .aliases(List.of(t.tableName))
                .classification(t.junction ? EntityClassification.TRANSACTIONAL
                        : OntologyDerivationService.guessClassification(t.entityName))
                .confidence(0.9d)
                .certification(CertificationMetadata.generated())
                .termFamily(t.termFamily)
                .physicalTableRef(t.fullName)
                .junctionTable(t.junction ? Boolean.TRUE : null)
                .fields(fields)
                .build();
    }

    private static String defaultColumnDescription(TableMeta t, ColumnMeta c) {
        if (Boolean.TRUE.equals(c.allNull)) {
            return "Column " + c.name + " on " + t.tableName + " (currently holds only NULL values).";
        }
        if (Boolean.TRUE.equals(c.pii)) {
            return "PII (" + c.piiCategory + ") column " + c.name + " on " + t.tableName + ".";
        }
        return "Column " + c.name + " (" + safeString(c.typeName, "unknown") + ") on " + t.tableName + ".";
    }

    private static String detectDateFormat(List<Object> samples) {
        if (samples == null || samples.isEmpty()) return null;
        int checked = 0;
        int isoDate = 0;
        int isoDt = 0;
        int usDate = 0;
        for (Object v : samples) {
            if (v == null) continue;
            String s = v.toString().trim();
            if (s.isEmpty()) continue;
            checked++;
            if (ISO_DATE.matcher(s).matches()) isoDate++;
            else if (ISO_DATETIME.matcher(s).matches()) isoDt++;
            else if (US_DATE.matcher(s).matches()) usDate++;
        }
        if (checked == 0) return null;
        if (isoDate == checked) return "yyyy-MM-dd";
        if (isoDt == checked) return "ISO-8601";
        if (usDate == checked) return "MM/dd/yyyy";
        return null;
    }

    private static String detectPiiCategory(String colName, List<Object> samples) {
        String lower = colName.toLowerCase(Locale.ROOT);
        if (lower.contains("email") || lower.contains("e_mail")) return "EMAIL";
        if (lower.contains("ssn") || lower.contains("social_security")) return "SSN";
        if (lower.contains("phone") || lower.contains("mobile") || lower.contains("tel_no")) return "PHONE";
        if (lower.contains("credit_card") || lower.contains("card_number") || lower.contains("iban")) return "FINANCIAL_ACCOUNT";
        if (lower.contains("ip_addr") || lower.equals("ip")) return "IP_ADDRESS";
        if (lower.contains("birth_date") || lower.equals("dob")) return "DATE_OF_BIRTH";

        if (samples != null && !samples.isEmpty()) {
            int emailHits = 0;
            int ssnHits = 0;
            int phoneHits = 0;
            int ipHits = 0;
            int total = 0;
            for (Object v : samples) {
                if (!(v instanceof String s)) continue;
                String trimmed = s.trim();
                if (trimmed.isEmpty()) continue;
                total++;
                if (EMAIL_VALUE.matcher(trimmed).matches()) emailHits++;
                else if (SSN_VALUE.matcher(trimmed).matches()) ssnHits++;
                else if (IP_VALUE.matcher(trimmed).matches()) ipHits++;
                else if (trimmed.length() >= 10 && PHONE_VALUE.matcher(trimmed).matches()
                        && trimmed.replaceAll("[^0-9]", "").length() >= 10) {
                    phoneHits++;
                }
            }
            if (total > 0) {
                if (emailHits * 2 >= total) return "EMAIL";
                if (ssnHits * 2 >= total) return "SSN";
                if (ipHits * 2 >= total) return "IP_ADDRESS";
                if (phoneHits * 2 >= total) return "PHONE";
            }
        }
        return null;
    }

    private static FieldType mapFieldType(ColumnMeta c) {
        return switch (c.sqlType) {
            case Types.TINYINT, Types.SMALLINT, Types.INTEGER, Types.BIGINT -> FieldType.INTEGER;
            case Types.FLOAT, Types.REAL, Types.DOUBLE, Types.NUMERIC, Types.DECIMAL -> FieldType.DECIMAL;
            case Types.BOOLEAN, Types.BIT -> FieldType.BOOLEAN;
            case Types.DATE -> FieldType.DATE;
            case Types.TIMESTAMP, Types.TIMESTAMP_WITH_TIMEZONE -> FieldType.DATETIME;
            default -> {
                String tn = c.typeName != null ? c.typeName.toUpperCase(Locale.ROOT) : "";
                if (tn.contains("INT")) yield FieldType.INTEGER;
                if (tn.contains("DEC") || tn.contains("NUM") || tn.contains("REAL") || tn.contains("DOUBLE") || tn.contains("FLOAT")) {
                    yield FieldType.DECIMAL;
                }
                if (tn.contains("BOOL")) yield FieldType.BOOLEAN;
                if (tn.contains("TIMESTAMP") || tn.contains("DATETIME")) yield FieldType.DATETIME;
                if (tn.contains("DATE")) yield FieldType.DATE;
                yield FieldType.STRING;
            }
        };
    }

    private static boolean looksLikeFkColumn(String colName) {
        String l = colName.toLowerCase(Locale.ROOT);
        return (l.endsWith("_id") || l.endsWith("_key") || l.endsWith("_code")
                || (l.endsWith("id") && l.length() > 2)) && !l.equals("id");
    }

    private static String extractCopyPrefix(String tableName) {
        var m = COPY_PREFIX.matcher(tableName);
        return m.matches() ? m.group(1) : null;
    }

    private static String relationNameForFk(String fkCol, String targetEntity) {
        return "REFERENCES_" + targetEntity.toUpperCase(Locale.ROOT);
    }

    private static String quoteTable(TableMeta t) {
        if (!isBlank(t.schema)) {
            return quoteIdent(t.schema) + "." + quoteIdent(t.tableName);
        }
        return quoteIdent(t.tableName);
    }

    private static String quoteIdent(String ident) {
        return "\"" + ident.replace("\"", "\"\"") + "\"";
    }

    private static String toPascalCase(String raw) {
        String[] parts = raw.split("[^A-Za-z0-9]+");
        StringBuilder sb = new StringBuilder();
        for (String p : parts) {
            if (p.isEmpty()) continue;
            sb.append(Character.toUpperCase(p.charAt(0)));
            if (p.length() > 1) sb.append(p.substring(1).toLowerCase(Locale.ROOT));
        }
        return sb.length() > 0 ? sb.toString() : raw;
    }

    private static double round3(double v) {
        return Math.round(v * 1000.0) / 1000.0;
    }

    private static String safeString(String s, String fallback) {
        return isBlank(s) ? fallback : s.trim();
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    private static final class TableMeta {
        String schema;
        String tableName;
        String tableType;
        String fullName;
        String entityName;
        String termFamily;
        boolean junction;
        final List<String> primaryKeys = new ArrayList<>();
        final List<ColumnMeta> columns = new ArrayList<>();
        final List<DeclaredFk> declaredFks = new ArrayList<>();
    }

    private static final class ColumnMeta {
        String name;
        int sqlType;
        String typeName;
        boolean nullable;
        boolean primaryKey;
        String remarks;
        Double distinctRatio;
        Double nullRatio;
        Boolean unique;
        Boolean allNull;
        List<Object> sampleValues;
        List<String> enumValues;
        String detectedDateFormat;
        Boolean pii;
        String piiCategory;
    }

    private record DeclaredFk(String sourceColumn, String targetTable, String targetFullName, String targetColumn) {}
}
