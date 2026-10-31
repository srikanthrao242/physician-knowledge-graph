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
 * Stores an uploaded document's chunks immediately, then extracts candidate clinical facts and assigns medical codes
 * to them in a background job, chunk by chunk. Jobs run one at a time because each chunk is a local-model call;
 * progress is read with {@link #jobStatus(String)}. Coding is skipped while no code systems are loaded.
 */
@Service
public class DocumentIngestionService {
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Map<String, Job> jobs = new ConcurrentHashMap<>();
    private final AllegroGraphClient allegroGraphClient;
    private final ClinicalFactExtractor factExtractor;
    private final ClinicalCoder coder;
    private final AppProperties properties;

    public DocumentIngestionService(AllegroGraphClient allegroGraphClient, ClinicalFactExtractor factExtractor,
                                    ClinicalCoder coder, AppProperties properties) {
        this.allegroGraphClient = allegroGraphClient;
        this.factExtractor = factExtractor;
        this.coder = coder;
        this.properties = properties;
    }

    /** Stores the document, replacing any earlier upload with the same file name for this patient. */
    public Map<String, Object> ingest(String patientId, String fileName, List<String> chunks) {
        allegroGraphClient.deleteDocumentsNamed(patientId, fileName);
        String documentId = allegroGraphClient.storeDocument(patientId, fileName, chunks);
        List<ChunkText> chunkTexts = new ArrayList<>();
        for (int i = 0; i < chunks.size(); i++) {
            chunkTexts.add(new ChunkText(AllegroGraphClient.chunkUri(documentId, i + 1), chunks.get(i), true));
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("documentId", documentId);
        result.put("patientId", patientId);
        result.put("fileName", fileName);
        result.put("chunksStored", chunks.size());
        result.put("jobId", startJob(patientId, chunkTexts));
        return result;
    }

    /**
     * Queues extraction for chunks that have no facts yet, e.g. documents uploaded before extraction was added, and
     * coding for chunks whose facts have no codes yet, e.g. because the code systems were loaded afterwards.
     */
    public Map<String, Object> extractMissingFacts(String patientId) {
        List<ChunkText> chunkTexts = new ArrayList<>();
        allegroGraphClient.chunksWithoutFacts(patientId).rows()
                .forEach(row -> chunkTexts.add(new ChunkText(row.get("chunk"), row.get("chunkText"), true)));
        if (!coder.loadedSystems().isEmpty()) {
            allegroGraphClient.chunksWithoutCodes(patientId).rows()
                    .forEach(row -> chunkTexts.add(new ChunkText(row.get("chunk"), row.get("chunkText"), false)));
        }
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
        status.put("codesStored", job.codesStored.get());
        status.put("codingEnabled", job.codingEnabled);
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
        String model = "ollama:" + properties.chat().model();
        try {
            Map<CodeSystem, ClinicalCoder.LoadedSystem> codeSystems = coder.loadedSystems();
            job.codingEnabled = !codeSystems.isEmpty();
            for (ChunkText chunk : chunks) {
                if (chunk.extractFacts()) {
                    ClinicalFactExtractor.Extraction extraction = factExtractor.extract(chunk.text());
                    allegroGraphClient.storeFacts(job.patientId, chunk.uri(), extraction.facts(), model);
                    job.factsStored.addAndGet(extraction.facts().size());
                    job.factsRejected.addAndGet(extraction.rejected());
                }
                if (job.codingEnabled) {
                    List<ClinicalCoder.Coding> codings = coder.code(chunk.text(), factsToCode(job.patientId, chunk.uri()), codeSystems);
                    allegroGraphClient.storeCodings(job.patientId, chunk.uri(), codings, model);
                    job.codesStored.addAndGet(codings.size());
                }
                job.chunksDone.incrementAndGet();
            }
            job.status = "DONE";
        } catch (RuntimeException exception) {
            job.error = exception.getMessage();
            job.status = "FAILED";
        }
    }

    private List<ClinicalCoder.FactToCode> factsToCode(String patientId, String chunkUri) {
        return allegroGraphClient.factsForCoding(patientId, chunkUri).rows().stream()
                .filter(row -> row.containsKey("fact"))
                .map(row -> new ClinicalCoder.FactToCode(row.get("fact"), row.get("type"), row.get("name"),
                        row.getOrDefault("value", ""), row.get("status"), row.get("evidence")))
                .toList();
    }

    @PreDestroy
    void shutdown() {
        executor.shutdownNow();
    }

    /** extractFacts is false for a chunk whose facts are already stored and only need codes. */
    private record ChunkText(String uri, String text, boolean extractFacts) {
    }

    private static final class Job {
        private final String patientId;
        private final int chunksTotal;
        private final AtomicInteger chunksDone = new AtomicInteger();
        private final AtomicInteger factsStored = new AtomicInteger();
        private final AtomicInteger factsRejected = new AtomicInteger();
        private final AtomicInteger codesStored = new AtomicInteger();
        private volatile boolean codingEnabled;
        private volatile String status = "QUEUED";
        private volatile String error;

        private Job(String patientId, int chunksTotal) {
            this.patientId = patientId;
            this.chunksTotal = chunksTotal;
        }
    }
}
