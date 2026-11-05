package com.physiciankg.patientkg;

import jakarta.annotation.PreDestroy;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Stores an uploaded document's chunks immediately, then extracts candidate clinical facts and assigns medical codes
 * to them in a background job, chunk by chunk. Jobs run one at a time because each chunk is a local-model call;
 * progress is read with {@link #jobStatus(String)}. Coding is skipped while no code systems are loaded.
 */
@Service
public class DocumentIngestionService {
    private static final Logger log = LoggerFactory.getLogger(DocumentIngestionService.class);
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
        Optional<LocalDate> documentDate = DocumentDates.find(chunks);
        String documentId = allegroGraphClient.storeDocument(patientId, fileName, documentDate, chunks);
        log.info("Stored {} for patient {}: document {}, {} chunks, document date {}", fileName, patientId, documentId,
                chunks.size(), documentDate.map(LocalDate::toString).orElse("not found"));
        List<ChunkText> chunkTexts = new ArrayList<>();
        for (int i = 0; i < chunks.size(); i++) {
            chunkTexts.add(new ChunkText(AllegroGraphClient.chunkUri(documentId, i + 1), chunks.get(i), true));
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("documentId", documentId);
        result.put("patientId", patientId);
        result.put("fileName", fileName);
        result.put("chunksStored", chunks.size());
        result.put("jobId", startJob(patientId, fileName, chunkTexts));
        return result;
    }

    /**
     * Queues extraction for chunks that have no facts yet, e.g. documents uploaded before extraction was added, and
     * coding for chunks whose facts have no codes yet, e.g. because the code systems were loaded afterwards. Documents
     * without a date get one here if their text states it.
     */
    public Map<String, Object> extractMissingFacts(String patientId) {
        addMissingDocumentDates(patientId);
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
        result.put("jobId", chunkTexts.isEmpty() ? null : startJob(patientId, "missing facts and codes", chunkTexts));
        return result;
    }

    private void addMissingDocumentDates(String patientId) {
        Map<String, List<String>> chunksByDocument = new LinkedHashMap<>();
        allegroGraphClient.chunksOfUndatedDocuments(patientId).rows().forEach(row ->
                chunksByDocument.computeIfAbsent(row.get("document"), document -> new ArrayList<>()).add(row.get("chunkText")));
        chunksByDocument.forEach((document, chunks) -> DocumentDates.find(chunks)
                .ifPresent(date -> allegroGraphClient.storeDocumentDate(patientId, document, date)));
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

    private String startJob(String patientId, String source, List<ChunkText> chunks) {
        String jobId = UUID.randomUUID().toString();
        Job job = new Job(jobId, patientId, source, chunks.size());
        jobs.put(jobId, job);
        log.info("Job {} queued for patient {}: {}, {} chunks", jobId, patientId, source, chunks.size());
        executor.submit(() -> run(job, chunks));
        return jobId;
    }

    /**
     * Stops at the first failure (usually Ollama being unavailable); the document stays stored and the
     * remaining chunks can be processed later with {@link #extractMissingFacts(String)}. Logs carry identifiers, counts,
     * and timings, not chunk text, so patient text stays out of the log.
     */
    private void run(Job job, List<ChunkText> chunks) {
        job.status = "RUNNING";
        String model = "ollama:" + properties.chat().model();
        long jobStart = System.nanoTime();
        log.info("Job {} started after {} s in the queue: {}", job.id, seconds(job.queuedAt), job.source);
        try {
            Map<CodeSystem, ClinicalCoder.LoadedSystem> codeSystems = coder.loadedSystems();
            job.codingEnabled = !codeSystems.isEmpty();
            for (ChunkText chunk : chunks) {
                int facts = 0;
                int rejected = 0;
                int codes = 0;
                long extractionStart = System.nanoTime();
                if (chunk.extractFacts()) {
                    ClinicalFactExtractor.Extraction extraction = factExtractor.extract(chunk.text());
                    allegroGraphClient.storeFacts(job.patientId, chunk.uri(), extraction.facts(), model);
                    facts = extraction.facts().size();
                    rejected = extraction.rejected();
                    job.factsStored.addAndGet(facts);
                    job.factsRejected.addAndGet(rejected);
                }
                long codingStart = System.nanoTime();
                if (job.codingEnabled) {
                    List<ClinicalCoder.Coding> codings = coder.code(chunk.text(), factsToCode(job.patientId, chunk.uri()), codeSystems);
                    allegroGraphClient.storeCodings(job.patientId, chunk.uri(), codings, model);
                    codes = codings.size();
                    job.codesStored.addAndGet(codes);
                }
                log.info("Job {} chunk {}/{}: {} facts, {} rejected, {} codes; extraction {} s, coding {} s", job.id,
                        job.chunksDone.get() + 1, job.chunksTotal, facts, rejected, codes,
                        (codingStart - extractionStart) / 1_000_000_000, seconds(codingStart));
                job.chunksDone.incrementAndGet();
            }
            job.status = "DONE";
            log.info("Job {} done in {} s: {}, {} chunks, {} facts, {} rejected, {} codes", job.id, seconds(jobStart),
                    job.source, job.chunksTotal, job.factsStored.get(), job.factsRejected.get(), job.codesStored.get());
        } catch (RuntimeException exception) {
            job.error = exception.getMessage();
            job.status = "FAILED";
            log.error("Job {} failed after {}/{} chunks: {}", job.id, job.chunksDone.get(), job.chunksTotal, job.source, exception);
        }
    }

    private static long seconds(long sinceNanos) {
        return (System.nanoTime() - sinceNanos) / 1_000_000_000;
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
        private final String id;
        private final String patientId;
        private final String source;
        private final long queuedAt = System.nanoTime();
        private final int chunksTotal;
        private final AtomicInteger chunksDone = new AtomicInteger();
        private final AtomicInteger factsStored = new AtomicInteger();
        private final AtomicInteger factsRejected = new AtomicInteger();
        private final AtomicInteger codesStored = new AtomicInteger();
        private volatile boolean codingEnabled;
        private volatile String status = "QUEUED";
        private volatile String error;

        private Job(String id, String patientId, String source, int chunksTotal) {
            this.id = id;
            this.patientId = patientId;
            this.source = source;
            this.chunksTotal = chunksTotal;
        }
    }
}
