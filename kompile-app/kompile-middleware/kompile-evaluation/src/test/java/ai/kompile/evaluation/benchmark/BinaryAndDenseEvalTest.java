/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.evaluation.benchmark;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.ZipFile;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Pure unit tests for {@link BinaryAndDenseEvalRunner} (zero native ND4J/encoder initialization).
 */
class BinaryAndDenseEvalTest {

    private static final ObjectMapper OM = new ObjectMapper();

    @Test
    void materializesValidBinaryXlsxWithFormulasAndValidPdf(@TempDir Path dir) throws Exception {
        List<BinaryAndDenseEvalRunner.EvalCase> cases = BinaryAndDenseEvalRunner.materializeBinaryCorpus(dir);
        assertEquals(8, cases.size());

        Path xlsx = dir.resolve("q1_logistics_shipments.xlsx");
        assertTrue(Files.isRegularFile(xlsx));
        try (ZipFile zip = new ZipFile(xlsx.toFile())) {
            assertNotNull(zip.getEntry("xl/workbook.xml"));
            assertNotNull(zip.getEntry("xl/worksheets/sheet1.xml"));
            assertNotNull(zip.getEntry("xl/worksheets/sheet2.xml"));
            String sheet1 = new String(zip.getInputStream(zip.getEntry("xl/worksheets/sheet1.xml")).readAllBytes(),
                    StandardCharsets.UTF_8);
            assertTrue(sheet1.contains("<f>SUM(F2:F5)</f><v>26360</v>"), sheet1);
        }

        Path pdf = dir.resolve("q1_freight_audit_report.pdf");
        assertTrue(Files.isRegularFile(pdf));
        String pdfText = Files.readString(pdf, StandardCharsets.ISO_8859_1);
        assertTrue(pdfText.startsWith("%PDF-1.4"));
        assertTrue(pdfText.contains("AlpsCargo | 98.1% | 0 | 7.0%"));
        assertTrue(pdfText.contains("PO-88412"));
        assertTrue(pdfText.contains("%%EOF"));
    }

    @Test
    void provisionsFolderLocalDenseEncoderWithFp16Disabled(@TempDir Path dir) throws Exception {
        Path fakeModels = dir.resolve("global-models");
        Path bgeSrc = fakeModels.resolve("bge-base-en-v1.5");
        Files.createDirectories(bgeSrc);
        Files.writeString(bgeSrc.resolve("model.sdz"), "stub-model");
        Files.writeString(bgeSrc.resolve("vocab.txt"), "[PAD]\n[UNK]\nhello\n");

        Path proj = dir.resolve("eval-project");
        Files.createDirectories(proj);
        assertTrue(BinaryAndDenseEvalRunner.provisionLocalDenseEncoder(proj, fakeModels, "bge-base-en-v1.5"));

        assertTrue(Files.isRegularFile(proj.resolve("data/models/encoders/bge-base-en-v1.5/model.sdz")));
        assertTrue(Files.isRegularFile(proj.resolve("data/models/encoders/bge-base-en-v1.5/vocab.txt")));
        JsonNode nd4j = OM.readTree(Files.readString(proj.resolve("config/nd4j-environment-config.json")));
        assertFalse(nd4j.path("optimizerFp16").asBoolean(true), "optimizerFp16 MUST be false for BGE");
        JsonNode reg = OM.readTree(Files.readString(proj.resolve("data/models/registry.json")));
        assertEquals("bge-base-en-v1.5", reg.path("default_dense_encoder").asText());
        JsonNode manifest = OM.readTree(Files.readString(proj.resolve("kompile.project.json")));
        assertEquals("ENCODER", manifest.path("models").get(0).path("role").asText());
        assertEquals("bge-base-en-v1.5", manifest.path("models").get(0).path("registryModelId").asText());
    }

    @Test
    void scoresNumericAndEntityAnswersDeterministically() {
        var c1 = new BinaryAndDenseEvalRunner.EvalCase(
                "t1", "pdf_table", "q", "AlpsCargo (98.1%)", List.of("AlpsCargo", "98.1%"), 98.1);
        assertEquals(1.0, BinaryAndDenseEvalRunner.scoreCase(c1, "AlpsCargo had 98.1% on-time rate."));
        assertEquals(0.5, BinaryAndDenseEvalRunner.scoreCase(c1, "The rate was 98.1%."));
    }
}
