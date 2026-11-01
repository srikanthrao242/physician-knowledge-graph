package com.physiciankg.patientkg;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;

/**
 * Extracts candidate clinical facts from one text chunk with the local LLM. A fact is kept only when its
 * evidence quote appears verbatim in the chunk, so every stored fact is traceable to source text.
 */
@Service
public class ClinicalFactExtractor {
    static final List<String> FACT_TYPES = List.of("Condition", "Medication", "Observation", "Allergy", "Procedure", "FollowUp");
    private static final List<String> STATUSES = List.of("present", "negated", "past", "uncertain");
    private static final Set<String> GENERIC_WORDS = Set.of(
            "the", "and", "with", "for", "from", "not", "known", "unknown", "patient", "sample", "synthetic", "other", "none");
    private static final Map<String, String> ABBREVIATIONS = Map.ofEntries(
            Map.entry("bp", "blood pressure"), Map.entry("hr", "heart rate pulse"), Map.entry("rr", "respiratory rate"),
            Map.entry("spo2", "oxygen saturation"), Map.entry("temp", "temperature"), Map.entry("wt", "weight"),
            Map.entry("bmi", "body mass index"), Map.entry("hba1c", "glycated haemoglobin hemoglobin a1c"),
            Map.entry("hb", "hemoglobin haemoglobin"), Map.entry("wbc", "white blood cell count"),
            Map.entry("nkda", "no known drug allergies medication"), Map.entry("nka", "no known allergies"),
            Map.entry("htn", "hypertension"), Map.entry("dm", "diabetes"), Map.entry("t2dm", "type 2 diabetes"),
            Map.entry("copd", "chronic obstructive pulmonary disease"), Map.entry("uti", "urinary tract infection"),
            Map.entry("urti", "upper respiratory tract infection"), Map.entry("sob", "shortness of breath"),
            Map.entry("ecg", "electrocardiogram"), Map.entry("ekg", "electrocardiogram"),
            Map.entry("bd", "twice daily"), Map.entry("bid", "twice daily"), Map.entry("od", "once daily"),
            Map.entry("tds", "three times daily"), Map.entry("tid", "three times daily"));

    private static final Pattern DOSE_CHANGE = Pattern.compile(
            "(?i)\\b(?:reduc|decreas|lower|increas|rais|chang|adjust|titrat)\\w*\\b[^.]*?\\bfrom\\s+\\d[\\d.,]*\\s*[a-z]+\\s+to\\s+(\\d[\\d.,]*\\s*[a-z]+)");

    private static final String SYSTEM_PROMPT = """
            Extract clinical facts from a piece of text from a physician's document. Reply with JSON only.

            Fact types:
            - Condition: diagnoses, problems, symptoms. name = the condition.
            - Medication: name = drug name; value = dose with unit; frequency = how often; status "past" if stopped.
            - Observation: vital signs, lab results, exam findings. name = what was measured, e.g. "Blood pressure"; \
            value = result with unit, e.g. "160/100 mmHg".
            - Allergy: name = substance; value = reaction if stated.
            - Procedure: procedures, surgeries, investigations ordered or done.
            - FollowUp: advice, care-plan items, referrals, review dates. name = short description.

            Rules:
            - evidence must be copied word for word from the text: the shortest exact phrase that states the fact, \
            usually 2 to 8 words, not the whole sentence. Never reword it. When one phrase states several facts \
            ("denies cough and chest pain"), use that same exact phrase as the evidence for each of them.
            - Only extract what the text states. Do not infer or add medical knowledge.
            - status: "present" for current facts, "negated" when the text says it is absent (e.g. "no known \
            allergies", "denies chest pain"), "past" for history or stopped medications, "uncertain" when the text \
            says it is only possible, suspected, likely, or to be ruled out (e.g. "rule out heart failure", "likely \
            diabetic kidney disease", "?pneumonia").
            - Facts about family members ("father had a heart attack", "mother has diabetes") are not the patient's: \
            do not extract them.
            - value, frequency, and date are optional: include them only when the text states them; leave them out \
            otherwise. date is the date as written in the text.
            - Return {"facts": []} if there are none.
            - Ignore patient identifiers, names, addresses, and administrative text.

            Example text: "MRN 12345. BP 160/100. Known diabetes. Continue metformin 500 mg twice daily. NKDA. Review after 2 weeks."
            {"facts": [
             {"type": "Observation", "name": "Blood pressure", "value": "160/100", "status": "present", "evidence": "BP 160/100"},
             {"type": "Condition", "name": "Diabetes", "status": "present", "evidence": "Known diabetes"},
             {"type": "Medication", "name": "Metformin", "value": "500 mg", "frequency": "twice daily", "status": "present", "evidence": "metformin 500 mg twice daily"},
             {"type": "Allergy", "name": "Drug allergies", "status": "negated", "evidence": "NKDA"},
             {"type": "FollowUp", "name": "Review after 2 weeks", "status": "present", "evidence": "Review after 2 weeks"}
            ]}
            """;

    private final OllamaClient ollamaClient;
    private final ObjectMapper objectMapper;

    public ClinicalFactExtractor(OllamaClient ollamaClient, ObjectMapper objectMapper) {
        this.ollamaClient = ollamaClient;
        this.objectMapper = objectMapper;
    }

    public Extraction extract(String chunkText) {
        String content = ollamaClient.chat(SYSTEM_PROMPT, "Text:\n" + chunkText, schema());
        JsonNode facts;
        try {
            facts = objectMapper.readTree(content).path("facts");
        } catch (IOException exception) {
            throw new IllegalStateException("The local model returned invalid JSON for fact extraction", exception);
        }

        String normalizedChunk = normalize(chunkText);
        Set<ClinicalFact> accepted = new LinkedHashSet<>();
        int rejected = 0;
        for (JsonNode node : facts) {
            ClinicalFact fact = withNewDose(new ClinicalFact(
                    node.path("type").asText(""), clean(node.path("name").asText("")), clean(node.path("value").asText("")),
                    clean(node.path("frequency").asText("")), clean(node.path("date").asText("")),
                    node.path("status").asText("present"), clean(node.path("evidence").asText(""))));
            boolean valid = FACT_TYPES.contains(fact.type())
                    && !fact.name().isEmpty()
                    && STATUSES.contains(fact.status())
                    && fact.evidence().length() >= 3
                    && normalizedChunk.contains(normalize(fact.evidence()))
                    && evidenceMentions(fact);
            if (valid) {
                accepted.add(fact);
            } else {
                rejected++;
            }
        }
        return new Extraction(new ArrayList<>(accepted), rejected);
    }

    /**
     * "Reduce lisinopril from 40 mg to 20 mg" means the drug continues at the new dose, but the model tends to mark it
     * "past" and leave the dose out. This is decided here because changing the prompt made the model drop other facts.
     * Uncertain or negated changes ("consider reducing") stay as they are.
     */
    static ClinicalFact withNewDose(ClinicalFact fact) {
        Matcher doseChange = DOSE_CHANGE.matcher(fact.evidence());
        if (!fact.type().equals("Medication") || !Set.of("present", "past").contains(fact.status()) || fact.name().isEmpty()
                || !normalize(fact.evidence()).contains(normalize(fact.name())) || !doseChange.find()) {
            return fact;
        }
        return new ClinicalFact(fact.type(), fact.name(), doseChange.group(1), fact.frequency(), fact.date(), "present", fact.evidence());
    }

    private JsonNode schema() {
        ObjectNode fact = objectMapper.createObjectNode().put("type", "object");
        ObjectNode fields = fact.putObject("properties");
        ArrayNode typeEnum = fields.putObject("type").put("type", "string").putArray("enum");
        FACT_TYPES.forEach(typeEnum::add);
        ArrayNode statusEnum = fields.putObject("status").put("type", "string").putArray("enum");
        STATUSES.forEach(statusEnum::add);
        for (String field : List.of("name", "value", "frequency", "date", "evidence")) {
            fields.putObject(field).put("type", "string");
        }
        // Optional fields keep the output short: generating JSON is most of the extraction time on a local model.
        ArrayNode required = fact.putArray("required");
        List.of("type", "name", "status", "evidence").forEach(required::add);

        ObjectNode schema = objectMapper.createObjectNode().put("type", "object");
        schema.putObject("properties").putObject("facts").put("type", "array").set("items", fact);
        schema.putArray("required").add("facts");
        return schema;
    }

    /**
     * The evidence must state the fact, not just be a quote from somewhere in the chunk: it has to contain the
     * fact's value or a meaningful word of its name (compared by its first five letters, so "diabetic" supports
     * "Diabetes"). Common clinical abbreviations in the evidence count as their expansion.
     */
    static boolean evidenceMentions(ClinicalFact fact) {
        String evidence = normalize(fact.evidence());
        StringBuilder expanded = new StringBuilder(evidence);
        for (String word : evidence.split("[^a-z0-9]+")) {
            String expansion = ABBREVIATIONS.get(word);
            if (expansion != null) {
                expanded.append(' ').append(expansion);
            }
        }
        String searchable = expanded.toString();
        if (!fact.value().isEmpty() && searchable.contains(normalize(fact.value()))) {
            return true;
        }
        for (String word : normalize(fact.name()).split("[^a-z0-9]+")) {
            if (word.length() >= 3 && !GENERIC_WORDS.contains(word) && searchable.contains(word.substring(0, Math.min(word.length(), 5)))) {
                return true;
            }
        }
        return false;
    }

    private static String clean(String value) {
        return value.trim().replaceAll("^[\"'“”]+|[\"'“”]+$", "").replaceAll("\\s+", " ");
    }

    private static String normalize(String value) {
        return value.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").trim();
    }

    public record ClinicalFact(String type, String name, String value, String frequency, String date, String status, String evidence) {
    }

    public record Extraction(List<ClinicalFact> facts, int rejected) {
    }
}
