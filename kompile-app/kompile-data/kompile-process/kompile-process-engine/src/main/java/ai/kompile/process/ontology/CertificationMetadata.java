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

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;

/**
 * Governance and expert-certification metadata attached to ontology elements
 * (entity types, fields, relationships, and derived metrics).
 *
 * <p>Distinguishes automated first-draft generation ({@link GenerationStatus#GENERATED} or
 * {@link GenerationStatus#FALLBACK}) from human-reviewed and certified business definitions so
 * subsequent automated induction/enrichment passes preserve curated edits.</p>
 */
@Data
@Builder
@AllArgsConstructor
@NoArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
public class CertificationMetadata {

    public enum GenerationStatus {
        GENERATED,
        FALLBACK,
        MANUAL
    }

    private boolean certified;
    private boolean nameCertified;
    private boolean descriptionCertified;
    private GenerationStatus generationStatus;
    private String certifiedBy;
    private Instant certifiedAt;
    private String ownerGroup;
    private String note;

    public static CertificationMetadata generated() {
        return CertificationMetadata.builder()
                .certified(false)
                .nameCertified(false)
                .descriptionCertified(false)
                .generationStatus(GenerationStatus.GENERATED)
                .build();
    }

    public static CertificationMetadata fallback(String note) {
        return CertificationMetadata.builder()
                .certified(false)
                .nameCertified(false)
                .descriptionCertified(false)
                .generationStatus(GenerationStatus.FALLBACK)
                .note(note)
                .build();
    }

    public static CertificationMetadata certified(String certifiedBy, String note) {
        return CertificationMetadata.builder()
                .certified(true)
                .nameCertified(true)
                .descriptionCertified(true)
                .generationStatus(GenerationStatus.MANUAL)
                .certifiedBy(certifiedBy)
                .certifiedAt(Instant.now())
                .note(note)
                .build();
    }

    @JsonIgnore
    public boolean isFullyCertified() {
        return certified || (nameCertified && descriptionCertified);
    }

    @JsonIgnore
    public boolean isProtectedFromAutomatedOverwrite() {
        return certified || nameCertified || descriptionCertified
                || generationStatus == GenerationStatus.MANUAL;
    }
}
