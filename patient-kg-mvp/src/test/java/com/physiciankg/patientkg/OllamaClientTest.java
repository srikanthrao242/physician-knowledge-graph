package com.physiciankg.patientkg;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class OllamaClientTest {
    private static final List<Map<String, String>> ROWS = List.of(
            Map.of("name", "Penicillin", "value", "hives", "fileName", "note.pdf", "chunkNumber", "3"),
            Map.of("name", "Sulfa drugs", "value", "rash", "fileName", "note.pdf", "chunkNumber", "3"),
            Map.of("name", "Aspirin", "fileName", "labs.pdf", "chunkNumber", "1"));

    @Test
    void replacesRowNumbersWithTheRowsSources() {
        assertThat(OllamaClient.resolveCitations("Penicillin causes hives [1]. Aspirin [3].", ROWS))
                .isEqualTo("Penicillin causes hives [note.pdf, chunk 3]. Aspirin [labs.pdf, chunk 1].");
        assertThat(OllamaClient.resolveCitations("Allergic to both [1, 3].", ROWS))
                .isEqualTo("Allergic to both [note.pdf, chunk 3; labs.pdf, chunk 1].");
    }

    @Test
    void mergesCitationsThatResolveToTheSameChunk() {
        assertThat(OllamaClient.resolveCitations("Penicillin and sulfa drugs [1][2].", ROWS))
                .isEqualTo("Penicillin and sulfa drugs [note.pdf, chunk 3].");
        assertThat(OllamaClient.resolveCitations("Penicillin and sulfa drugs [1, 2].", ROWS))
                .isEqualTo("Penicillin and sulfa drugs [note.pdf, chunk 3].");
    }

    @Test
    void removesCitationsTheModelInventedOrThatPointNowhere() {
        assertThat(OllamaClient.resolveCitations("Allergic to penicillin [note.pdf, chunk 1].", ROWS))
                .isEqualTo("Allergic to penicillin.");
        assertThat(OllamaClient.resolveCitations("Allergic to penicillin [7].", ROWS))
                .isEqualTo("Allergic to penicillin.");
        assertThat(OllamaClient.resolveCitations("There are 2 documents [1].", List.of(Map.of("documentCount", "2"))))
                .isEqualTo("There are 2 documents.");
    }
}
