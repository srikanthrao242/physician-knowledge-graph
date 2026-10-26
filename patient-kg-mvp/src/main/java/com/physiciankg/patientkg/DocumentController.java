package com.physiciankg.patientkg;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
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
@RequestMapping("/api/patients/{patientId}")
public class DocumentController {
    private final TextExtractionService extractionService;
    private final AllegroGraphClient allegroGraphClient;
    private final AppProperties properties;

    public DocumentController(TextExtractionService extractionService, AllegroGraphClient allegroGraphClient, AppProperties properties) {
        this.extractionService = extractionService;
        this.allegroGraphClient = allegroGraphClient;
        this.properties = properties;
    }

    @PostMapping("/documents")
    public Map<String, Object> upload(@PathVariable String patientId, @RequestParam("file") MultipartFile file) throws IOException {
        requireSafePatientId(patientId);
        if (file.isEmpty()) {
            throw new IllegalArgumentException("Upload a non-empty file");
        }

        List<String> chunks = extractionService.extractChunks(file);
        Path patientDirectory = Path.of(properties.storageRoot(), patientId).toAbsolutePath().normalize();
        Files.createDirectories(patientDirectory);
        String safeFileName = Path.of(file.getOriginalFilename() == null ? "upload" : file.getOriginalFilename()).getFileName().toString();
        Files.copy(file.getInputStream(), patientDirectory.resolve(safeFileName), StandardCopyOption.REPLACE_EXISTING);
        String documentId = allegroGraphClient.storeDocument(patientId, safeFileName, chunks);

        return Map.of("documentId", documentId, "patientId", patientId, "chunksStored", chunks.size(), "status", "EXTRACTED");
    }

    @GetMapping("/search")
    public Map<String, Object> search(@PathVariable String patientId, @RequestParam String text) {
        requireSafePatientId(patientId);
        if (text.isBlank() || text.length() > 200) {
            throw new IllegalArgumentException("Search text must contain 1 to 200 characters");
        }
        return Map.of("patientId", patientId, "query", text, "matches", allegroGraphClient.searchPatientText(patientId, text));
    }

    private void requireSafePatientId(String patientId) {
        if (!patientId.matches("[A-Za-z0-9_-]{1,64}")) {
            throw new IllegalArgumentException("Patient ID must contain only letters, numbers, underscores, or hyphens");
        }
    }
}
