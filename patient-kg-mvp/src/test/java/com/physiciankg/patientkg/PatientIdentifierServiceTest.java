package com.physiciankg.patientkg;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class PatientIdentifierServiceTest {
    private final PatientIdentifierService service = new PatientIdentifierService();

    @Test
    void splitsAFileThatCoversSeveralPatients() {
        Map<String, List<String>> split = service.splitByMrn(List.of(
                "SYNTHETIC SAMPLE cover page.",
                "Consultation note. Patient ID DEMO-1001. Persistent cough.",
                "Vital signs. Blood pressure 118/76 mmHg.",
                "Laboratory report. Patient ID: DEMO-1001. Hemoglobin 13.8 g/dL.",
                "Discharge summary. Patient ID: DEMO-1002. Abdominal ultrasound.",
                "End of synthetic discharge summary."));

        assertThat(split.keySet()).containsExactly("DEMO-1001", "DEMO-1002");
        assertThat(split.get("DEMO-1001")).hasSize(4).first().asString().contains("cover page");
        assertThat(split.get("DEMO-1002")).containsExactly(
                "Discharge summary. Patient ID: DEMO-1002. Abdominal ultrasound.", "End of synthetic discharge summary.");
    }

    @Test
    void ignoresLabelsFollowedByOrdinaryWords() {
        Map<String, List<String>> split = service.splitByMrn(List.of(
                "MRN: 12345. This is not a real medical record and is for testing.", "Plan reviewed."));

        assertThat(split.keySet()).containsExactly("12345");
    }

    @Test
    void rejectsAChunkThatMentionsTwoPatients() {
        assertThatThrownBy(() -> service.splitByMrn(List.of("MRN 1001 seen with MRN 1002.")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("more than one MRN");
    }

    @Test
    void rejectsADocumentWithoutAnMrn() {
        assertThatThrownBy(() -> service.splitByMrn(List.of("Blood pressure 118/76 mmHg.")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("No MRN");
    }
}
