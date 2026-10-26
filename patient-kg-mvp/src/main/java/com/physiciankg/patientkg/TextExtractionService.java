package com.physiciankg.patientkg;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import org.apache.tika.Tika;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

@Service
public class TextExtractionService {
    // Sentence end followed by the start of a new sentence. Decimals such as "7.5" and titles or abbreviations
    // such as "Dr. K. Rao" and "No. 5" are not treated as sentence ends.
    private static final Pattern SENTENCE_BOUNDARY = Pattern.compile(
            "(?<=[.!?;])(?<!\\b[A-Z]\\.)(?<!\\b(?:Dr|Mr|Mrs|Ms|Mx|Prof|Sr|Jr|St|No|vs|approx|e\\.g|i\\.e)\\.)\\s+(?=[A-Z0-9(\\[\"'])");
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

    /**
     * Packs whole sentences into chunks of at most chunk-size characters, so a fact such as "BP 160/100" is never
     * split between chunks. A single sentence longer than chunk-size is split at word boundaries.
     */
    List<String> chunk(String text) {
        int chunkSize = properties.chunkSize();
        List<String> chunks = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        for (String sentence : SENTENCE_BOUNDARY.split(text)) {
            for (String piece : splitLongSentence(sentence, chunkSize)) {
                if (current.length() > 0 && current.length() + 1 + piece.length() > chunkSize) {
                    chunks.add(current.toString());
                    current.setLength(0);
                }
                if (current.length() > 0) {
                    current.append(' ');
                }
                current.append(piece);
            }
        }
        if (current.length() > 0) {
            chunks.add(current.toString());
        }
        return chunks;
    }

    private List<String> splitLongSentence(String sentence, int chunkSize) {
        List<String> pieces = new ArrayList<>();
        String remaining = sentence;
        while (remaining.length() > chunkSize) {
            int end = remaining.lastIndexOf(' ', chunkSize);
            if (end <= 0) {
                end = chunkSize;
            }
            pieces.add(remaining.substring(0, end).trim());
            remaining = remaining.substring(end).trim();
        }
        if (!remaining.isEmpty()) {
            pieces.add(remaining);
        }
        return pieces;
    }
}
