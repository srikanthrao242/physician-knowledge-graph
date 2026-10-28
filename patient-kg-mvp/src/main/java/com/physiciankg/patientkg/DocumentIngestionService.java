package com.physiciankg.patientkg;

import jakarta.annotation.PreDestroy;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.stereotype.Service;

/**
 * Stores an uploaded document's chunks immediately, then extracts candidate clinical facts in a background job.
 * Jobs run one at a time because each chunk is a local-model call; progress is read with {@link #jobStatus(String)}.
 */
@Service
public class DocumentIngestionService {
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Map<String, Job> jobs = new ConcurrentHashMap<>();
    private final AllegroGraphClient allegroGraphClient;
    private final ClinicalFactExtractor factExtractor;
    private final AppProperties properties;

    public DocumentIngestionService(AllegroGraphClient allegroGraphClient, ClinicalFactExtractor factExtractor, AppProperties properties) {
        this.allegroGraphClient = allegroGraphClient;
        this.factExtractor = factExtractor;
        this.properties = properties;
    }

    /** Stores the document, replacing any earlier upload with the same file name for this patient. */
    public Map<String, Object> ingest(String patientId, String fileName, List<String> chunks) {
        allegroGraphClient.deleteDocumentsNamed(patientId, fileName);
        String documentId = allegroGraphClient.storeDocument(patientId, fileName, chunks);
        List<ChunkText> chunkTexts = new ArrayList<>();
        for (int i = 0; i < chunks.size(); i++) {
            chunkTexts.add(new ChunkText(AllegroGraphClient.chunkUri(documentId, i + 1), chunks.get(i)));
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("documentId", documentId);
        result.put("patientId", patientId);
        result.put("fileName", fileName);
        result.put("chunksStored", chunks.size());
        result.put("jobId", startJob(patientId, chunkTexts));
        return result;
    }

    /** Queues extraction for chunks that have no facts yet, e.g. documents uploaded before extraction was added. */
    public Map<String, Object> extractMissingFacts(String patientId) {
        List<ChunkText> chunkTexts = allegroGraphClient.chunksWithoutFacts(patientId).rows().stream()
                .map(row -> new ChunkText(row.get("chunk"), row.get("chunkText")))
                .toList();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("patientId", patientId);
        result.put("chunksQueued", chunkTexts.size());
        result.put("jobId", chunkTexts.isEmpty() ? null : startJob(patientId, chunkTexts));
        return result;
    }

    public Map<String, Object> jobStatus(String jobId) {
        Job job = jobs.get(jobId);
        if (job == null) {
            throw new IllegalArgumentException("Unknown job: " + jobId);
        }
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("jobId", jobId);
        status.put("patientId", job.patientId);
        status.put("status", job.status);
        status.put("chunksDone", job.chunksDone.get());
        status.put("chunksTotal", job.chunksTotal);
        status.put("factsStored", job.factsStored.get());
        status.put("factsRejected", job.factsRejected.get());
        if (job.error != null) {
            status.put("error", job.error);
        }
        return status;
    }

    private String startJob(String patientId, List<ChunkText> chunks) {
        String jobId = UUID.randomUUID().toString();
        Job job = new Job(patientId, chunks.size());
        jobs.put(jobId, job);
        executor.submit(() -> run(job, chunks));
        return jobId;
    }

    /**
     * Stops at the first failure (usually Ollama being unavailable); the document stays stored and the
     * remaining chunks can be processed later with {@link #extractMissingFacts(String)}.
     */
    private void run(Job job, List<ChunkText> chunks) {
        job.status = "RUNNING";
        try {
            for (ChunkText chunk : chunks) {
                ClinicalFactExtractor.Extraction extraction = factExtractor.extract(chunk.text());
                allegroGraphClient.storeFacts(job.patientId, chunk.uri(), extraction.facts(), "ollama:" + properties.chat().model());
                job.factsStored.addAndGet(extraction.facts().size());
                job.factsRejected.addAndGet(extraction.rejected());
                job.chunksDone.incrementAndGet();
            }
            job.status = "DONE";
        } catch (RuntimeException exception) {
            job.error = exception.getMessage();
            job.status = "FAILED";
        }
    }

    @PreDestroy
    void shutdown() {
        executor.shutdownNow();
    }

    private record ChunkText(String uri, String text) {
    }

    private static final class Job {
        private final String patientId;
        private final int chunksTotal;
        private final AtomicInteger chunksDone = new AtomicInteger();
        private final AtomicInteger factsStored = new AtomicInteger();
        private final AtomicInteger factsRejected = new AtomicInteger();
        private volatile String status = "QUEUED";
        private volatile String error;

        private Job(String patientId, int chunksTotal) {
            this.patientId = patientId;
            this.chunksTotal = chunksTotal;
        }
    }
}
