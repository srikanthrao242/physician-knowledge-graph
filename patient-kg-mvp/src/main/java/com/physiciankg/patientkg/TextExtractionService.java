package com.physiciankg.patientkg;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import org.apache.tika.Tika;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

@Service
public class TextExtractionService {
    private final Tika tika = new Tika();
    private final AppProperties properties;

    public TextExtractionService(AppProperties properties) {
        this.properties = properties;
    }

    public List<String> extractChunks(MultipartFile file) throws IOException {
        try (InputStream input = file.getInputStream()) {
            String extractedText = tika.parseToString(input).replaceAll("\\s+", " ").trim();
            if (extractedText.isBlank()) {
                throw new IllegalArgumentException("No text was extracted. This MVP needs OCR configured for scanned or handwritten documents.");
            }
            return chunk(extractedText);
        } catch (org.apache.tika.exception.TikaException exception) {
            throw new IllegalArgumentException("Could not extract text from the uploaded document", exception);
        }
    }

    private List<String> chunk(String text) {
        List<String> chunks = new ArrayList<>();
        int chunkSize = properties.chunkSize();
        for (int start = 0; start < text.length(); start += chunkSize) {
            int end = Math.min(text.length(), start + chunkSize);
            chunks.add(text.substring(start, end));
        }
        return chunks;
    }
}
