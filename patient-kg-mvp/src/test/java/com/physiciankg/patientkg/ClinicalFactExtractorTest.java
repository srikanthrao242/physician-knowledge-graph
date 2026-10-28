package com.physiciankg.patientkg;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

class ClinicalFactExtractorTest {
    private static final String CHUNK = "MRN 12345. BP 160/100.  Known diabetes. Continue metformin 500 mg\ntwice daily.";

    @Test
    void keepsOnlyFactsWhoseEvidenceIsInTheChunk() {
        OllamaClient ollamaClient = mock(OllamaClient.class);
        when(ollamaClient.chat(anyString(), anyString(), any())).thenReturn("""
                {"facts": [
                  {"type": "Medication", "name": "Metformin", "value": "500 mg", "frequency": "twice daily", "date": "", "status": "present", "evidence": "Continue metformin 500 mg twice daily"},
                  {"type": "Condition", "name": "Diabetes", "value": "", "frequency": "", "date": "", "status": "present", "evidence": "\\"known diabetes\\""},
                  {"type": "Condition", "name": "Hypertension", "value": "", "frequency": "", "date": "", "status": "present", "evidence": "Patient has hypertension"},
                  {"type": "Diagnosis", "name": "Diabetes", "value": "", "frequency": "", "date": "", "status": "present", "evidence": "Known diabetes"},
                  {"type": "Observation", "name": "", "value": "160/100", "frequency": "", "date": "", "status": "present", "evidence": "BP 160/100"}
                ]}
                """);

        ClinicalFactExtractor.Extraction extraction = new ClinicalFactExtractor(ollamaClient, new ObjectMapper()).extract(CHUNK);

        assertThat(extraction.facts()).extracting(ClinicalFactExtractor.ClinicalFact::name).containsExactly("Metformin", "Diabetes");
        assertThat(extraction.facts().get(1).evidence()).isEqualTo("known diabetes");
        assertThat(extraction.rejected()).isEqualTo(3);
    }

    @Test
    void rejectsFactsWhoseEvidenceDoesNotStateThem() {
        // Real outputs from a 1B model on the sample PDF: verbatim quotes that do not support the fact.
        assertThat(ClinicalFactExtractor.evidenceMentions(fact("Medication", "Synthetic Sample", "", "NOT A REAL PATIENT RECORD"))).isFalse();
        assertThat(ClinicalFactExtractor.evidenceMentions(fact("Medication", "Unknown medication", "",
                "A real report should include laboratory-specific reference intervals and authorized verification."))).isFalse();
        assertThat(ClinicalFactExtractor.evidenceMentions(fact("Medication", "No known medication", "", "This sample contains illustrative values only."))).isFalse();
    }

    @Test
    void acceptsEvidenceThatStatesTheFactThroughValueStemOrAbbreviation() {
        assertThat(ClinicalFactExtractor.evidenceMentions(fact("Observation", "Blood pressure", "160/100", "BP 160/100"))).isTrue();
        assertThat(ClinicalFactExtractor.evidenceMentions(fact("Condition", "Diabetes", "", "known diabetic"))).isTrue();
        assertThat(ClinicalFactExtractor.evidenceMentions(fact("Allergy", "Drug allergies", "", "NKDA"))).isTrue();
        assertThat(ClinicalFactExtractor.evidenceMentions(fact("Medication", "Example medication A (placeholder)", "500 mg",
                "Medication Example medication A (placeholder)"))).isTrue();
    }

    private static ClinicalFactExtractor.ClinicalFact fact(String type, String name, String value, String evidence) {
        return new ClinicalFactExtractor.ClinicalFact(type, name, value, "", "", "present", evidence);
    }
}
