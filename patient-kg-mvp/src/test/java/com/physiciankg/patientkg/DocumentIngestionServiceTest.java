package com.physiciankg.patientkg;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

@ExtendWith(OutputCaptureExtension.class)
class DocumentIngestionServiceTest {
    private static final String CHUNK_TEXT = "Visit date: 2026-10-20. Secret clinical sentence about metformin.";

    private AllegroGraphClient allegroGraphClient;
    private ClinicalFactExtractor factExtractor;
    private ClinicalCoder coder;
    private DocumentIngestionService service;

    @BeforeEach
    void setUp() {
        allegroGraphClient = mock(AllegroGraphClient.class);
        factExtractor = mock(ClinicalFactExtractor.class);
        coder = mock(ClinicalCoder.class);
        AppProperties properties = mock(AppProperties.class);
        when(properties.chat()).thenReturn(new AppProperties.Chat("http://localhost:11434", "test-model", 100));
        when(allegroGraphClient.storeDocument(anyString(), anyString(), any(), any())).thenReturn("doc-1");
        when(coder.loadedSystems()).thenReturn(Map.of());
        service = new DocumentIngestionService(allegroGraphClient, factExtractor, coder, properties);
    }

    @AfterEach
    void tearDown() {
        service.shutdown();
    }

    @Test
    void logsProgressWithoutPatientText(CapturedOutput output) throws InterruptedException {
        when(factExtractor.extract(CHUNK_TEXT)).thenReturn(new ClinicalFactExtractor.Extraction(List.of(), 1));

        String jobId = (String) service.ingest("482915", "note.pdf", List.of(CHUNK_TEXT)).get("jobId");

        awaitFinished(jobId);
        assertThat(service.jobStatus(jobId)).containsEntry("status", "DONE");
        assertThat(output).contains("Stored note.pdf for patient 482915: document doc-1, 1 chunks, document date 2026-10-20")
                .contains("Job " + jobId + " queued for patient 482915: note.pdf, 1 chunks")
                .contains("Job " + jobId + " chunk 1/1: 0 facts, 1 rejected, 0 codes")
                .contains("Job " + jobId + " done in")
                .doesNotContain("Secret clinical sentence");
    }

    @Test
    void logsAFailedJob(CapturedOutput output) throws InterruptedException {
        when(factExtractor.extract(CHUNK_TEXT)).thenThrow(new IllegalStateException("Could not reach Ollama"));

        String jobId = (String) service.ingest("482915", "note.pdf", List.of(CHUNK_TEXT)).get("jobId");

        awaitFinished(jobId);
        assertThat(service.jobStatus(jobId)).containsEntry("status", "FAILED");
        assertThat(output).contains("Job " + jobId + " failed after 0/1 chunks: note.pdf").contains("Could not reach Ollama");
    }

    private void awaitFinished(String jobId) throws InterruptedException {
        for (int attempt = 0; attempt < 500; attempt++) {
            Object status = service.jobStatus(jobId).get("status");
            if ("DONE".equals(status) || "FAILED".equals(status)) {
                return;
            }
            Thread.sleep(10);
        }
        throw new AssertionError("Job did not finish");
    }
}
