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

    private static Map<String, String> coded(String name, String chunk, String system, String code, String source) {
        return Map.of("name", name, "status", "present", "fileName", "note.pdf", "chunkNumber", chunk,
                "codeSystem", system, "code", code, "codingSource", source);
    }

    /** A client whose model always gives this reply; the prompt it was sent is kept in promptSeen. */
    private static OllamaClient modelReplying(String reply, StringBuilder promptSeen) {
        return new OllamaClient(null, null, null) {
            @Override
            String chat(String system, String user, com.fasterxml.jackson.databind.JsonNode format) {
                promptSeen.append(user);
                return reply;
            }
        };
    }

    private static final AllegroGraphClient.QueryResult CODED_FACTS = new AllegroGraphClient.QueryResult(List.of(), List.of(
            coded("Type 2 diabetes", "1", "ICD-10-CM", "E11.8", "suggested"),
            coded("Type 2 diabetes", "1", "ICD-11", "5A11", "suggested"),
            coded("Hypertension", "2", "ICD-10-CM", "I10", "document")));

    @Test
    void theModelSeesOneRowPerFactAndCodesOnlyWhenTheQuestionAsksForThem() {
        StringBuilder plain = new StringBuilder();
        modelReplying("Diabetic [1].", plain).writeAnswer("Is the patient diabetic?", List.of(), CODED_FACTS);
        assertThat(plain).contains("Result rows (2)").doesNotContain("E11.8").doesNotContain("5A11");

        StringBuilder forCodes = new StringBuilder();
        modelReplying("Codes [1].", forCodes).writeAnswer("What are the ICD codes?", List.of(), CODED_FACTS);
        assertThat(forCodes).contains("Result rows (2)").contains("codes: ICD-10-CM E11.8 (suggested); ICD-11 5A11 (suggested)");
    }

    @Test
    void writesCodesAfterTheFirstMentionOfTheFact() {
        String answer = modelReplying("The patient has type 2 diabetes, which is poorly controlled [1]. Type 2 diabetes since 2017 [1].", new StringBuilder())
                .writeAnswer("Is the patient diabetic?", List.of(), CODED_FACTS);

        assertThat(answer).isEqualTo("The patient has type 2 diabetes (ICD-10-CM E11.8 (suggested); ICD-11 5A11 (suggested)), which is poorly controlled "
                + "[note.pdf, chunk 1]. Type 2 diabetes since 2017 [note.pdf, chunk 1].");
    }

    @Test
    void factsWithTheSameCodesGetThemOnceOnTheLongestMention() {
        assertThat(OllamaClient.insertCodes("Type 2 diabetes mellitus was confirmed. Type 2 diabetes is present.", List.of(
                coded("Type 2 diabetes", "1", "ICD-10-CM", "E11.8", "suggested"),
                coded("Type 2 diabetes mellitus", "2", "ICD-10-CM", "E11.8", "suggested"))))
                .isEqualTo("Type 2 diabetes mellitus (ICD-10-CM E11.8 (suggested)) was confirmed. Type 2 diabetes is present.");
    }

    @Test
    void doesNotRepeatCodesTheModelWrote() {
        String answer = modelReplying("Type 2 diabetes (ICD-10-CM E11.8 (suggested); ICD-11 5A11 (suggested)) [1].", new StringBuilder())
                .writeAnswer("What are the ICD codes?", List.of(), CODED_FACTS);

        assertThat(answer).isEqualTo("Type 2 diabetes (ICD-10-CM E11.8 (suggested); ICD-11 5A11 (suggested)) [note.pdf, chunk 1].");
    }

    @Test
    void listsCodesOfACitedFactTheAnswerDoesNotName() {
        assertThat(modelReplying("The patient is diabetic [1].", new StringBuilder()).writeAnswer("Is the patient diabetic?", List.of(), CODED_FACTS))
                .isEqualTo("""
                        The patient is diabetic [note.pdf, chunk 1].

                        **Medical codes** (unverified):
                        - Type 2 diabetes: ICD-10-CM E11.8 (suggested); ICD-11 5A11 (suggested)""");
    }

    @Test
    void ignoresFactsTheAnswerNeitherCitesNorNames() {
        assertThat(modelReplying("The patient has hypertension.", new StringBuilder()).writeAnswer("What diseases?", List.of(), CODED_FACTS))
                .isEqualTo("The patient has hypertension (ICD-10-CM I10 (from the document)).");
    }

    private static Map<String, String> medication(String value, String status, String file, String chunk) {
        return Map.of("name", "Lisinopril", "value", value, "status", status, "fileName", file, "chunkNumber", chunk);
    }

    @Test
    void marksTheNewestRowOfAFactAsLatest() {
        Map<String, String> reported = medication("40 mg", "present", "consult.pdf", "2");
        Map<String, String> reduced = medication("20 mg", "present", "consult.pdf", "4");

        assertThat(OllamaClient.latestFacts(List.of(medication("20 mg", "present", "old.pdf", "3"), reported, reduced))).containsExactly(reduced);
    }

    @Test
    void withinAChunkAPresentRowBeatsAPastOne() {
        Map<String, String> current = medication("80 mg", "present", "consult.pdf", "5");

        assertThat(OllamaClient.latestFacts(List.of(current, medication("40 mg", "past", "consult.pdf", "5")))).containsExactly(current);
    }

    @Test
    void aFactStoppedInALaterChunkIsLatestAsPast() {
        Map<String, String> stopped = medication("100 mg", "past", "consult.pdf", "5");

        assertThat(OllamaClient.latestFacts(List.of(medication("100 mg", "present", "note.pdf", "6"), stopped))).containsExactly(stopped);
    }

    @Test
    void aFactWithOneRowIsNotMarked() {
        assertThat(OllamaClient.latestFacts(List.of(medication("100 mg", "present", "note.pdf", "6")))).isEmpty();
    }

    @Test
    void factsWithTheSameCodesShareALine() {
        assertThat(OllamaClient.codeSection(List.of(
                coded("Type 2 diabetes", "1", "ICD-10-CM", "E11.8", "suggested"),
                coded("Type 2 diabetes mellitus", "2", "ICD-10-CM", "E11.8", "suggested"))))
                .isEqualTo("\n\n**Medical codes** (unverified):\n- Type 2 diabetes, Type 2 diabetes mellitus: ICD-10-CM E11.8 (suggested)");
    }

    @Test
    void replacesRowNumbersWithTheRowsSources() {
        assertThat(OllamaClient.resolveCitations("Penicillin causes hives [1]. Aspirin [3].", ROWS))
                .isEqualTo("Penicillin causes hives [note.pdf, chunk 3]. Aspirin [labs.pdf, chunk 1].");
        assertThat(OllamaClient.resolveCitations("Allergic to both [1, 3].", ROWS))
                .isEqualTo("Allergic to both [note.pdf, chunk 3; labs.pdf, chunk 1].");
    }

    @Test
    void groupsSeveralChunksOfOneFileIntoOneCitation() {
        List<Map<String, String>> rows = List.of(
                Map.of("name", "Diabetes", "fileName", "note.pdf", "chunkNumber", "1"),
                Map.of("name", "Diabetes", "fileName", "note.pdf", "chunkNumber", "4"),
                Map.of("name", "Diabetes", "fileName", "labs.pdf", "chunkNumber", "2"));

        assertThat(OllamaClient.resolveCitations("Diabetic [1, 2, 3].", rows)).isEqualTo("Diabetic [note.pdf, chunks 1, 4; labs.pdf, chunk 2].");
    }

    @Test
    void resolvesCitationRanges() {
        assertThat(OllamaClient.resolveCitations("Allergic to these [1-3].", ROWS))
                .isEqualTo("Allergic to these [note.pdf, chunk 3; labs.pdf, chunk 1].");
        assertThat(OllamaClient.resolveCitations("Aspirin [3-99].", ROWS)).isEqualTo("Aspirin [labs.pdf, chunk 1].");
        assertThat(OllamaClient.resolveCitations("Nothing here [24-30].", ROWS)).isEqualTo("Nothing here.");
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
