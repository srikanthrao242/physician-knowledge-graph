package com.physiciankg.patientkg;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ClinicalCoderTest {
    private static final Map<CodeSystem, ClinicalCoder.LoadedSystem> ICD10CM_ONLY = Map.of(CodeSystem.ICD10CM,
            new ClinicalCoder.LoadedSystem(CodeSystem.ICD10CM, "FY2027", "https://example.org/graph/terminology/icd10cm/FY2027"));

    private AllegroGraphClient allegroGraphClient;
    private OllamaClient ollamaClient;
    private ClinicalCoder coder;

    @BeforeEach
    void setUp() {
        allegroGraphClient = mock(AllegroGraphClient.class);
        ollamaClient = mock(OllamaClient.class);
        coder = new ClinicalCoder(allegroGraphClient, ollamaClient, new ObjectMapper());
        when(allegroGraphClient.select(anyString())).thenAnswer(invocation -> {
            String query = invocation.getArgument(0);
            if (query.contains("fti:match")) {
                return rows(Map.of("value", "I10", "display", "Essential (primary) hypertension"),
                        Map.of("value", "O10.019", "display", "Pre-existing essential hypertension complicating pregnancy, unspecified trimester"));
            }
            if (query.contains("kg:codeValue \"E11.9\"")) {
                return rows(Map.of("display", "Type 2 diabetes mellitus without complications"));
            }
            return rows();
        });
    }

    @SafeVarargs
    private static AllegroGraphClient.QueryResult rows(Map<String, String>... rows) {
        return new AllegroGraphClient.QueryResult(List.of(), List.of(rows));
    }

    private static ClinicalCoder.FactToCode fact(String uri, String name, String status, String evidence) {
        return new ClinicalCoder.FactToCode(uri, "Condition", name, "", status, evidence);
    }

    @Test
    void neverCodesNegatedOrUncertainFacts() {
        List<ClinicalCoder.Coding> codings = coder.code("No history of stroke. Rule out heart failure.", List.of(
                fact("f1", "Stroke", "negated", "No history of stroke"),
                fact("f2", "Heart failure", "uncertain", "Rule out heart failure")), ICD10CM_ONLY);

        assertThat(codings).isEmpty();
        verify(allegroGraphClient, never()).select(anyString());
        verify(ollamaClient, never()).chat(anyString(), anyString(), any());
    }

    @Test
    void usesACodeWrittenInTheDocumentWhenItExists() {
        List<ClinicalCoder.Coding> codings = coder.code("Assessment: type 2 diabetes (ICD-10: E11.9). Continue metformin.",
                List.of(fact("f1", "Type 2 diabetes", "present", "type 2 diabetes")), ICD10CM_ONLY);

        assertThat(codings).singleElement().satisfies(coding -> {
            assertThat(coding.code()).isEqualTo("E11.9");
            assertThat(coding.source()).isEqualTo("document");
            assertThat(coding.display()).isEqualTo("Type 2 diabetes mellitus without complications");
        });
        verify(ollamaClient, never()).chat(anyString(), anyString(), any());
    }

    @Test
    void keepsOnlyCandidateCodesAndCachesDecisions() {
        when(ollamaClient.chat(anyString(), anyString(), any())).thenReturn("""
                {"codings": [
                  {"item": 1, "code": "I10", "confidence": "high"},
                  {"item": 2, "code": "I11.9", "confidence": "high"}
                ]}
                """);
        List<ClinicalCoder.FactToCode> facts = List.of(
                fact("f1", "Hypertension", "present", "Hypertension since 2019"),
                fact("f2", "Hypertensive heart disease", "present", "Hypertension since 2019"));

        List<ClinicalCoder.Coding> codings = coder.code("Hypertension since 2019.", facts, ICD10CM_ONLY);

        // I11.9 was not among item 2's candidates, so it is dropped rather than stored.
        assertThat(codings).singleElement().satisfies(coding -> {
            assertThat(coding.factUri()).isEqualTo("f1");
            assertThat(coding.code()).isEqualTo("I10");
            assertThat(coding.source()).isEqualTo("suggested");
            assertThat(coding.confidence()).isEqualTo("high");
            assertThat(coding.version()).isEqualTo("FY2027");
        });

        List<ClinicalCoder.Coding> again = coder.code("Known hypertension.",
                List.of(fact("f3", "hypertension", "present", "Known hypertension")), ICD10CM_ONLY);

        assertThat(again).singleElement().satisfies(coding -> assertThat(coding.code()).isEqualTo("I10"));
        verify(ollamaClient, times(1)).chat(anyString(), anyString(), any());
    }

    @Test
    void storesNothingWhenTheModelChoosesNoneOrIsUnsure() {
        when(ollamaClient.chat(anyString(), anyString(), any())).thenReturn("""
                {"codings": [{"item": 1, "code": "NONE", "confidence": "high"}, {"item": 2, "code": "I10", "confidence": "low"}]}
                """);

        assertThat(coder.code("Hypertension. Raised blood pressure.", List.of(
                fact("f1", "Hypertension", "present", "Hypertension"),
                fact("f2", "Raised blood pressure", "present", "Raised blood pressure")), ICD10CM_ONLY)).isEmpty();
    }

    @Test
    void ranksCandidatesByMatchedWordsThenShortness() {
        assertThat(ClinicalCoder.searchWords("Chronic kidney disease, stage 3a")).containsExactly("chronic", "kidney", "disease", "stage", "3a");
        assertThat(ClinicalCoder.searchWords("Mild swelling of both ankles")).containsExactly("swelling", "ankles");
        // "neuropathy" inside "polyneuropathy" counts in full; "diabetes" only by its stem against "diabetic".
        assertThat(ClinicalCoder.matchScore("Type 2 diabetes mellitus with diabetic polyneuropathy", List.of("diabetic", "neuropathy"))).isEqualTo(4);
        assertThat(ClinicalCoder.matchScore("Hypertensive heart disease", List.of("hypertension"))).isEqualTo(1);

        List<ClinicalCoder.Candidate> candidates = coder.search(ICD10CM_ONLY.get(CodeSystem.ICD10CM), List.of("hypertension"), List.of("hypertension"));

        assertThat(candidates).extracting(ClinicalCoder.Candidate::code).containsExactly("I10", "O10.019");
    }

    @Test
    void findsTheSentenceAroundTheEvidence() {
        assertThat(ClinicalCoder.sentenceAround("BP 148/92. Assessment: diabetes (ICD-10: E11.9). Plan: diet.", "diabetes"))
                .isEqualTo("Assessment: diabetes (ICD-10: E11.9).");
    }
}
