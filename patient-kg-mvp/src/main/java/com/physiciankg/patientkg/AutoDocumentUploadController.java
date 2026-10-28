package com.physiciankg.patientkg;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api")
public class AutoDocumentUploadController {
    private final TextExtractionService extractionService;
    private final PatientIdentifierService patientIdentifierService;
    private final DocumentIngestionService ingestionService;
    private final AppProperties properties;

    public AutoDocumentUploadController(
            TextExtractionService extractionService,
            PatientIdentifierService patientIdentifierService,
            DocumentIngestionService ingestionService,
            AppProperties properties
    ) {
        this.extractionService = extractionService;
        this.patientIdentifierService = patientIdentifierService;
        this.ingestionService = ingestionService;
        this.properties = properties;
    }

    @PostMapping("/documents")
    public Map<String, Object> upload(@RequestParam("file") MultipartFile file) throws IOException {
        if (file.isEmpty()) {
            throw new IllegalArgumentException("Upload a non-empty file");
        }

        List<String> chunks = extractionService.extractChunks(file);
        Map<String, List<String>> chunksByPatient = patientIdentifierService.splitByMrn(chunks);
        String safeFileName = Path.of(file.getOriginalFilename() == null ? "upload" : file.getOriginalFilename()).getFileName().toString();

        List<Map<String, Object>> patients = new ArrayList<>();
        for (Map.Entry<String, List<String>> entry : chunksByPatient.entrySet()) {
            Path patientDirectory = Path.of(properties.storageRoot(), entry.getKey()).toAbsolutePath().normalize();
            Files.createDirectories(patientDirectory);
            try (InputStream input = file.getInputStream()) {
                Files.copy(input, patientDirectory.resolve(safeFileName), StandardCopyOption.REPLACE_EXISTING);
            }
            patients.add(ingestionService.ingest(entry.getKey(), safeFileName, entry.getValue()));
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("fileName", safeFileName);
        result.put("patientId", patients.get(0).get("patientId"));
        result.put("patients", patients);
        return result;
    }

    @GetMapping("/jobs/{jobId}")
    public Map<String, Object> jobStatus(@PathVariable String jobId) {
        return ingestionService.jobStatus(jobId);
    }
}
