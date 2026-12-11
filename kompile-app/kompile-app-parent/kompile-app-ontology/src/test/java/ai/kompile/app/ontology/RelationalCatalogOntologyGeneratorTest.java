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

import ai.kompile.process.ontology.EntityTypeDefinition;
import ai.kompile.process.ontology.FieldDefinition;
import ai.kompile.process.ontology.JoinEvidence;
import ai.kompile.process.ontology.OntologySchema;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;

import static org.assertj.core.api.Assertions.assertThat;

class RelationalCatalogOntologyGeneratorTest {

    @TempDir
    Path tempDir;

    @Test
    void profilesLiveSqliteDatabaseInfersVerifiedFksPiiEnumsJunctionAndTermFamilies() throws Exception {
        Path dbFile = tempDir.resolve("commerce.db");
        String jdbcUrl = "jdbc:sqlite:" + dbFile.toAbsolutePath();

        try (Connection conn = DriverManager.getConnection(jdbcUrl); Statement st = conn.createStatement()) {
            st.execute("PRAGMA foreign_keys = ON");
            st.execute("""
                    CREATE TABLE customers (
                        customer_id INTEGER PRIMARY KEY,
                        email TEXT NOT NULL,
                        segment TEXT NOT NULL,
                        created_date TEXT NOT NULL,
                        legacy_notes TEXT
                    )""");
            st.execute("""
                    CREATE TABLE orders (
                        order_id INTEGER PRIMARY KEY,
                        customer_id INTEGER NOT NULL REFERENCES customers(customer_id),
                        amount REAL NOT NULL
                    )""");
            // Undeclared semantic FK to customers(customer_id)
            st.execute("""
                    CREATE TABLE invoices (
                        invoice_id INTEGER PRIMARY KEY,
                        customer_id INTEGER NOT NULL,
                        invoice_total REAL NOT NULL
                    )""");
            // Junction table
            st.execute("""
                    CREATE TABLE tags (
                        tag_id INTEGER PRIMARY KEY,
                        tag_name TEXT NOT NULL
                    )""");
            st.execute("""
                    CREATE TABLE order_tags (
                        order_id INTEGER NOT NULL REFERENCES orders(order_id),
                        tag_id INTEGER NOT NULL REFERENCES tags(tag_id),
                        PRIMARY KEY (order_id, tag_id)
                    )""");
            // Term family copies + excluded temp table
            st.execute("CREATE TABLE old_products (product_id INTEGER PRIMARY KEY, name TEXT)");
            st.execute("CREATE TABLE new_products (product_id INTEGER PRIMARY KEY, name TEXT)");
            st.execute("CREATE TABLE internal_secret_audit (id INTEGER PRIMARY KEY)");

            for (int i = 1; i <= 10; i++) {
                String seg = (i % 2 == 0) ? "ENTERPRISE" : "SMB";
                st.execute("INSERT INTO customers VALUES (" + i + ", 'user" + i + "@acme.com', '" + seg
                        + "', '2025-06-0" + ((i % 9) + 1) + "', NULL)");
                st.execute("INSERT INTO orders VALUES (" + (100 + i) + ", " + i + ", " + (50.0 * i) + ")");
                st.execute("INSERT INTO invoices VALUES (" + (200 + i) + ", " + i + ", " + (50.0 * i) + ")");
            }
            st.execute("INSERT INTO tags VALUES (1, 'priority'), (2, 'recurring')");
            st.execute("INSERT INTO order_tags VALUES (101, 1), (102, 2)");
        }

        RelationalCatalogOntologyGenerator generator = new RelationalCatalogOntologyGenerator();
        RelationalCatalogOntologyGenerator.SqlDerivationResult result = generator.generate(
                new RelationalCatalogOntologyGenerator.DeriveSqlRequest(
                        jdbcUrl, null, null, null, "Commerce SQL Ontology",
                        null, null, "^internal_.*", 100,
                        true, true, true, true));

        OntologySchema draft = result.draft();
        assertThat(draft.getName()).isEqualTo("Commerce SQL Ontology");
        // internal_secret_audit excluded by deny regex
        assertThat(draft.getEntityTypes()).extracting(EntityTypeDefinition::getName)
                .doesNotContain("InternalSecretAudit")
                .contains("Customers", "Orders", "Invoices", "Tags", "OrderTags", "OldProducts", "NewProducts");

        EntityTypeDefinition customers = draft.getEntityTypes().stream()
                .filter(e -> "Customers".equals(e.getName())).findFirst().orElseThrow();
        FieldDefinition email = customers.getFields().stream()
                .filter(f -> "email".equals(f.getName())).findFirst().orElseThrow();
        assertThat(email.getProfile().getPii()).isTrue();
        assertThat(email.getProfile().getPiiCategory()).isEqualTo("EMAIL");
        assertThat(email.getProfile().getSampleValues()).isNull();

        FieldDefinition segment = customers.getFields().stream()
                .filter(f -> "segment".equals(f.getName())).findFirst().orElseThrow();
        assertThat(segment.getEnumValues()).containsExactlyInAnyOrder("ENTERPRISE", "SMB");

        FieldDefinition createdDate = customers.getFields().stream()
                .filter(f -> "created_date".equals(f.getName())).findFirst().orElseThrow();
        assertThat(createdDate.getProfile().getDetectedDateFormat()).isEqualTo("yyyy-MM-dd");

        FieldDefinition legacyNotes = customers.getFields().stream()
                .filter(f -> "legacy_notes".equals(f.getName())).findFirst().orElseThrow();
        assertThat(legacyNotes.getProfile().getAllNull()).isTrue();

        // Declared FKs + live-verified semantic FK (invoices.customer_id -> customers.customer_id)
        assertThat(result.declaredFks()).isGreaterThanOrEqualTo(3);
        assertThat(result.inferredFksVerified()).isGreaterThanOrEqualTo(1);
        assertThat(draft.getRelationshipTypes()).anyMatch(r ->
                "Invoices".equals(r.getSourceEntityType())
                        && "Customers".equals(r.getTargetEntityType())
                        && r.getJoinEvidence() != null
                        && r.getJoinEvidence().getMethod() == JoinEvidence.JoinDiscoveryMethod.VALUE_CONFIRMED
                        && Boolean.TRUE.equals(r.getJoinEvidence().getJoinVerified()));

        // Junction table + bridge metric
        assertThat(result.junctionTablesDetected()).isGreaterThanOrEqualTo(1);
        assertThat(draft.getMetrics()).isNotEmpty();

        // Term families
        EntityTypeDefinition oldP = draft.getEntityTypes().stream()
                .filter(e -> "OldProducts".equals(e.getName())).findFirst().orElseThrow();
        EntityTypeDefinition newP = draft.getEntityTypes().stream()
                .filter(e -> "NewProducts".equals(e.getName())).findFirst().orElseThrow();
        assertThat(oldP.getTermFamily()).isEqualTo("Products");
        assertThat(newP.getTermFamily()).isEqualTo("Products");
    }
}
