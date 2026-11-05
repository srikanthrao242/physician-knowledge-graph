package com.physiciankg.patientkg;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Natural-language chat over one patient's documents:
 * question → local LLM writes SPARQL parts → server checks and scopes the query → AllegroGraph → LLM writes a cited answer.
 */
@RestController
@RequestMapping("/api/patients/{patientId}")
public class PatientChatController {
    private static final int MAX_HISTORY_TURNS = 4;
    private static final Pattern FACT_CLASS = Pattern.compile("kg:(ClinicalFact|Condition|Medication|Observation|Allergy|Procedure|FollowUp)\\b");

    private final OllamaClient ollamaClient;
    private final PatientSparqlBuilder sparqlBuilder;
    private final AllegroGraphClient allegroGraphClient;

    public PatientChatController(OllamaClient ollamaClient, PatientSparqlBuilder sparqlBuilder, AllegroGraphClient allegroGraphClient) {
        this.ollamaClient = ollamaClient;
        this.sparqlBuilder = sparqlBuilder;
        this.allegroGraphClient = allegroGraphClient;
    }

    @PostMapping("/chat")
    public Map<String, Object> chat(@PathVariable String patientId, @RequestBody ChatRequest request) {
        PatientIds.requireSafe(patientId);
        String question = request.question() == null ? "" : request.question().trim();
        if (question.isEmpty() || question.length() > 1000) {
            throw new IllegalArgumentException("Question must contain 1 to 1000 characters");
        }
        List<OllamaClient.ChatTurn> history = request.history() == null ? List.of()
                : request.history().subList(Math.max(0, request.history().size() - MAX_HISTORY_TURNS), request.history().size());

        OllamaClient.SparqlPlan plan = ollamaClient.planQuery(question, history);
        if (!plan.canQuery()) {
            return response(plan.explanation(), null, plan.explanation(), new AllegroGraphClient.QueryResult(List.of(), List.of()));
        }

        String sparql;
        AllegroGraphClient.QueryResult result;
        try {
            sparql = sparqlBuilder.build(allegroGraphClient.patientGraphUri(patientId), plan.select(), plan.where(), plan.modifiers());
            result = allegroGraphClient.select(sparql);
        } catch (IllegalArgumentException | IllegalStateException firstFailure) {
            plan = ollamaClient.planQuery(question + "\n\nYour previous query parts were rejected with this error: "
                    + firstFailure.getMessage() + "\nReturn corrected parts that follow the rules.", history);
            sparql = sparqlBuilder.build(allegroGraphClient.patientGraphUri(patientId), plan.select(), plan.where(), plan.modifiers());
            result = allegroGraphClient.select(sparql);
        }

        if (result.rows().isEmpty() && FACT_CLASS.matcher(plan.where()).find()) {
            OllamaClient.SparqlPlan textPlan = ollamaClient.planQuery(question + "\n\nSearching extracted clinical facts returned no rows. "
                    + "Search the chunk text (kg:text) instead.", history);
            if (textPlan.canQuery()) {
                String textSparql = sparqlBuilder.build(allegroGraphClient.patientGraphUri(patientId), textPlan.select(), textPlan.where(), textPlan.modifiers());
                AllegroGraphClient.QueryResult textResult = allegroGraphClient.select(textSparql);
                if (!textResult.rows().isEmpty()) {
                    plan = textPlan;
                    sparql = textSparql;
                    result = textResult;
                }
            }
        }

        result = inTimeOrder(result, allegroGraphClient.documentDates(patientId));
        String answer = result.rows().isEmpty()
                ? "I found nothing in this patient's documents for that question. Searched for: " + plan.explanation()
                : ollamaClient.writeAnswer(question, history, result);
        return response(answer, sparql, plan.explanation(), result);
    }

    /**
     * Adds each row's document date and sorts rows about the same thing oldest first, whatever query the model wrote,
     * so the answer can tell which of several documents is the newest. Undated documents sort first. Results without
     * a file name, such as counts, are returned unchanged.
     */
    static AllegroGraphClient.QueryResult inTimeOrder(AllegroGraphClient.QueryResult result, Map<String, String> documentDates) {
        if (result.rows().stream().noneMatch(row -> row.containsKey("fileName"))) {
            return result;
        }
        List<Map<String, String>> rows = new ArrayList<>();
        for (Map<String, String> row : result.rows()) {
            Map<String, String> dated = new LinkedHashMap<>(row);
            String date = documentDates.get(row.get("fileName"));
            if (date != null) {
                dated.put("documentDate", date);
            }
            rows.add(dated);
        }
        rows.sort(Comparator.comparing((Map<String, String> row) -> row.getOrDefault("name", "").toLowerCase(Locale.ROOT))
                .thenComparing(row -> row.getOrDefault("documentDate", ""))
                .thenComparing(row -> row.getOrDefault("fileName", ""))
                .thenComparingInt(PatientChatController::chunkNumber));
        List<String> variables = new ArrayList<>(result.variables());
        if (!variables.contains("documentDate")) {
            variables.add("documentDate");
        }
        return new AllegroGraphClient.QueryResult(variables, rows);
    }

    private static int chunkNumber(Map<String, String> row) {
        String number = row.getOrDefault("chunkNumber", "");
        return number.matches("\\d{1,9}") ? Integer.parseInt(number) : 0;
    }

    private Map<String, Object> response(String answer, String sparql, String explanation, AllegroGraphClient.QueryResult result) {
        Set<Map<String, String>> sources = new LinkedHashSet<>();
        for (Map<String, String> row : result.rows()) {
            if (row.containsKey("fileName") && row.containsKey("chunkNumber")) {
                sources.add(Map.of("fileName", row.get("fileName"), "chunkNumber", row.get("chunkNumber")));
            }
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("answer", answer);
        body.put("sparql", sparql);
        body.put("explanation", explanation);
        body.put("columns", result.variables());
        body.put("rows", result.rows());
        body.put("sources", sources);
        return body;
    }

    public record ChatRequest(String question, List<OllamaClient.ChatTurn> history) {
    }
}
