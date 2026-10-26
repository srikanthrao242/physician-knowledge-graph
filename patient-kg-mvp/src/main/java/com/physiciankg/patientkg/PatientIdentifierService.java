package com.physiciankg.patientkg;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;

@Service
public class PatientIdentifierService {
    private static final Pattern MRN_PATTERN = Pattern.compile(
            "(?i)\\b(?:M\\.?\\s*R\\.?\\s*(?:NO\\.?|NUMBER)?|MRN\\.?|MEDICAL\\s+RECORD\\s+(?:NO\\.?|NUMBER)?|PATIENT\\s*(?:ID|NO\\.?|NUMBER))\\s*[:#-]?\\s*([A-Z0-9][A-Z0-9_-]{2,63})\\b");

    public String requireSingleMrn(List<String> chunks) {
        Set<String> detectedMrns = new LinkedHashSet<>();
        for (String chunk : chunks) {
            Matcher matcher = MRN_PATTERN.matcher(chunk);
            while (matcher.find()) {
                detectedMrns.add(matcher.group(1).toUpperCase());
            }
        }

        if (detectedMrns.isEmpty()) {
            throw new IllegalArgumentException("No MRN was found. Include a label such as 'MRN: 12345' or send the document for manual review.");
        }

        /*if (detectedMrns.size() > 1) {
            throw new IllegalArgumentException("More than one MRN was found. The document was not attached to any patient.");
        }*/
        return detectedMrns.iterator().next();
    }
}
