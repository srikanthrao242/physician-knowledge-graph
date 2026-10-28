package com.physiciankg.patientkg;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;

@Service
public class PatientIdentifierService {
    // The identifier must contain a digit, so phrases such as "medical record and" are not read as MRN "AND".
    private static final Pattern MRN_PATTERN = Pattern.compile(
            "(?i)\\b(?:M\\.?\\s*R\\.?\\s*(?:NO\\.?|NUMBER)?|MRN\\.?|MEDICAL\\s+RECORD\\s+(?:NO\\.?|NUMBER)?|PATIENT\\s*(?:ID|NO\\.?|NUMBER))\\s*[:#-]?\\s*((?=[A-Z0-9_-]*\\d)[A-Z0-9][A-Z0-9_-]{2,63})\\b");

    /**
     * Groups chunks by the patient they belong to, for files that bundle documents for several patients. A chunk
     * belongs to the MRN it mentions; a chunk without an MRN belongs to the MRN of the chunk before it, and chunks
     * before the first MRN belong to the first MRN.
     */
    public Map<String, List<String>> splitByMrn(List<String> chunks) {
        Map<String, List<String>> chunksByMrn = new LinkedHashMap<>();
        List<String> beforeFirstMrn = new ArrayList<>();
        String currentMrn = null;
        for (int i = 0; i < chunks.size(); i++) {
            Set<String> mrns = mrnsIn(chunks.get(i));
            if (mrns.size() > 1) {
                throw new IllegalArgumentException("Part " + (i + 1) + " of the document mentions more than one MRN " + mrns
                        + ", so it cannot be attached to a single patient. Upload each patient's document separately.");
            }
            if (mrns.size() == 1) {
                currentMrn = mrns.iterator().next();
            }
            if (currentMrn == null) {
                beforeFirstMrn.add(chunks.get(i));
            } else {
                List<String> patientChunks = chunksByMrn.computeIfAbsent(currentMrn, mrn -> new ArrayList<>());
                if (!beforeFirstMrn.isEmpty()) {
                    patientChunks.addAll(beforeFirstMrn);
                    beforeFirstMrn.clear();
                }
                patientChunks.add(chunks.get(i));
            }
        }

        if (chunksByMrn.isEmpty()) {
            throw new IllegalArgumentException("No MRN was found. Include a label such as 'MRN: 12345' or send the document for manual review.");
        }
        return chunksByMrn;
    }

    private Set<String> mrnsIn(String chunk) {
        Set<String> mrns = new LinkedHashSet<>();
        Matcher matcher = MRN_PATTERN.matcher(chunk);
        while (matcher.find()) {
            mrns.add(matcher.group(1).toUpperCase());
        }
        return mrns;
    }
}
