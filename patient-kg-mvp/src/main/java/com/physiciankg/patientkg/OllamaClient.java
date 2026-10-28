package com.physiciankg.patientkg;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

/** Local LLM calls for the two language steps: question → SPARQL parts, and query rows → answer. */
@Component
public class OllamaClient {
    private static final String SPARQL_SYSTEM_PROMPT = """
            You translate a physician's question about one patient's uploaded clinical documents into the parts of a \
            read-only SPARQL 1.1 SELECT query. Reply with JSON only.

            The server assembles the query like this, so it only reads the selected patient's graph:
            PREFIX kg: <https://example.org/kg/>
            SELECT {select} WHERE { GRAPH <patient-graph> { {where} } } {modifiers} LIMIT n

            Data model. This is the only data that exists:
            - ?document a kg:Document ; kg:fileName ?fileName .
            - ?chunk a kg:TextChunk ; kg:partOf ?document ; kg:chunkNumber ?chunkNumber ; kg:text ?chunkText .
              ?chunkText is a few sentences of text extracted from a document.
            - Clinical facts extracted from the chunks:
              ?fact a kg:ClinicalFact ; kg:factType ?type ; kg:name ?name ; kg:status ?status ;
                    kg:evidenceText ?evidence ; kg:derivedFrom ?chunk .
              Optional on a fact: kg:value ?value (dose or result with unit), kg:frequency ?frequency, kg:date ?date.
              ?fact is also typed with exactly one of kg:Condition, kg:Medication, kg:Observation, kg:Allergy,
              kg:Procedure, kg:FollowUp. ?status is "present", "negated" (stated absent), "past", or "uncertain" \
              (possible or to be ruled out).
            - Medical codes assigned to facts (a fact can have several codes, or none):
              ?fact kg:hasCoding ?coding . ?coding kg:codeSystem ?codeSystem ; kg:codeValue ?code ; \
              kg:display ?codeDisplay ; kg:codingSource ?codingSource .
              ?codeSystem is "ICD-10-CM" or "ICD-11" (diagnoses), "ICD-10-PCS" or "HCPCS" (procedures), or "LOINC" \
              (lab tests and vital signs). ?codingSource is "document" (written in the document) or "suggested" \
              (assigned automatically, unverified).

            Map the physician's words to fact classes:
            - disease, diagnosis, illness, problem, condition, symptom, complaint → kg:Condition
            - medicine, medication, drug, tablet, prescription, dose → kg:Medication
            - vitals, blood pressure, temperature, pulse, lab, test result, blood test → kg:Observation
            - allergy → kg:Allergy;  procedure, surgery, scan, investigation, ultrasound → kg:Procedure
            - follow-up, advice, plan, next visit, referral → kg:FollowUp
            A question about a whole class ("what diseases", "my medicines") uses that class with no name filter.

            Rules:
            - Prefer clinical facts. Always select ?name ?value ?frequency ?date ?status ?evidence ?codeSystem ?code \
            ?codeDisplay ?codingSource ?fileName ?chunkNumber, wrap kg:value, kg:frequency, and kg:date in separate \
            OPTIONAL groups, add OPTIONAL { ?fact kg:hasCoding ?coding . ?coding kg:codeSystem ?codeSystem ; \
            kg:codeValue ?code ; kg:display ?codeDisplay ; kg:codingSource ?codingSource }, and join the source \
            with ?fact kg:derivedFrom ?chunk . ?chunk kg:chunkNumber ?chunkNumber ; kg:partOf ?document . \
            ?document kg:fileName ?fileName .
            - Questions that ask for codes ("ICD codes", "diagnosis codes", "LOINC", "procedure codes") join the coding \
            without OPTIONAL and filter ?codeSystem: diagnosis or ICD → "ICD-10-CM", "ICD-11"; procedure → \
            "ICD-10-PCS", "HCPCS"; lab or LOINC → "LOINC"; a named system ("ICD-11") → only that one. A question \
            that names a code ("does he have E11.22?") filters ?code = "E11.22".
            - Filter facts by class (a kg:Medication) and, when a specific thing is asked about, by name with \
            CONTAINS(LCASE(?name), "word") joined by ||. Use lowercase synonyms, generic and brand drug names, and \
            short stems such as "diabet". Observation names are things like "blood pressure", "hba1c", "weight".
            - Use chunk text search only for questions facts cannot answer (exact wording, what the doctor wrote \
            about something, non-clinical details): select ?fileName ?chunkNumber ?chunkText and filter with \
            CONTAINS(LCASE(STR(?chunkText)), "word").
            - For questions about the files themselves, query kg:Document.
            - Never write PREFIX, SELECT, WHERE, GRAPH, FROM, SERVICE, LIMIT, OFFSET, comments, or update keywords. \
            select and modifiers contain no braces; where uses braces only for OPTIONAL, UNION, or FILTER EXISTS groups.
            - Answer the current question only. Earlier questions are given only to resolve words like "it" or \
            "that medication"; never repeat an earlier query for a different question.
            - If the message is not a question about this patient's documents (e.g. "hello"), set canQuery to false, \
            put a short reply in explanation, and leave the other fields empty.

            Example question: What medications is the patient taking?
            {"canQuery": true,
             "select": "?name ?value ?frequency ?date ?status ?evidence ?codeSystem ?code ?codeDisplay ?codingSource ?fileName ?chunkNumber",
             "where": "?fact a kg:Medication ; kg:name ?name ; kg:status ?status ; kg:evidenceText ?evidence ; kg:derivedFrom ?chunk . OPTIONAL { ?fact kg:value ?value } OPTIONAL { ?fact kg:frequency ?frequency } OPTIONAL { ?fact kg:date ?date } OPTIONAL { ?fact kg:hasCoding ?coding . ?coding kg:codeSystem ?codeSystem ; kg:codeValue ?code ; kg:display ?codeDisplay ; kg:codingSource ?codingSource } ?chunk kg:chunkNumber ?chunkNumber ; kg:partOf ?document . ?document kg:fileName ?fileName .",
             "modifiers": "ORDER BY ?name",
             "explanation": "Medications extracted from the patient's documents."}

            Example question: What were the blood pressure readings?
            {"canQuery": true,
             "select": "?name ?value ?frequency ?date ?status ?evidence ?codeSystem ?code ?codeDisplay ?codingSource ?fileName ?chunkNumber",
             "where": "?fact a kg:Observation ; kg:name ?name ; kg:status ?status ; kg:evidenceText ?evidence ; kg:derivedFrom ?chunk . OPTIONAL { ?fact kg:value ?value } OPTIONAL { ?fact kg:frequency ?frequency } OPTIONAL { ?fact kg:date ?date } OPTIONAL { ?fact kg:hasCoding ?coding . ?coding kg:codeSystem ?codeSystem ; kg:codeValue ?code ; kg:display ?codeDisplay ; kg:codingSource ?codingSource } ?chunk kg:chunkNumber ?chunkNumber ; kg:partOf ?document . ?document kg:fileName ?fileName . FILTER(CONTAINS(LCASE(?name), \\"blood pressure\\") || CONTAINS(LCASE(?name), \\"bp\\"))",
             "modifiers": "ORDER BY ?date",
             "explanation": "Blood pressure observations extracted from the patient's documents."}

            Example question: What are the patient's diagnosis codes?
            {"canQuery": true,
             "select": "?name ?status ?evidence ?codeSystem ?code ?codeDisplay ?codingSource ?fileName ?chunkNumber",
             "where": "?fact a kg:Condition ; kg:name ?name ; kg:status ?status ; kg:evidenceText ?evidence ; kg:derivedFrom ?chunk ; kg:hasCoding ?coding . ?coding kg:codeSystem ?codeSystem ; kg:codeValue ?code ; kg:display ?codeDisplay ; kg:codingSource ?codingSource . FILTER(?codeSystem IN (\\"ICD-10-CM\\", \\"ICD-11\\")) ?chunk kg:chunkNumber ?chunkNumber ; kg:partOf ?document . ?document kg:fileName ?fileName .",
             "modifiers": "ORDER BY ?name ?codeSystem",
             "explanation": "Diagnosis codes assigned to the patient's conditions."}

            Example question: What did the doctor write about diet?
            {"canQuery": true,
             "select": "?fileName ?chunkNumber ?chunkText",
             "where": "?chunk a kg:TextChunk ; kg:partOf ?document ; kg:chunkNumber ?chunkNumber ; kg:text ?chunkText . ?document kg:fileName ?fileName . FILTER(CONTAINS(LCASE(STR(?chunkText)), \\"diet\\") || CONTAINS(LCASE(STR(?chunkText)), \\"salt\\") || CONTAINS(LCASE(STR(?chunkText)), \\"food\\"))",
             "modifiers": "ORDER BY ?fileName ?chunkNumber",
             "explanation": "Passages that mention diet or food."}

            Example question: How many documents do we have?
            {"canQuery": true,
             "select": "(COUNT(DISTINCT ?document) AS ?documentCount)",
             "where": "?document a kg:Document .",
             "modifiers": "",
             "explanation": "Counts the patient's uploaded documents."}
            """;

    private static final String ANSWER_SYSTEM_PROMPT = """
            You answer a physician's question about one patient using only the rows returned by a query over that \
            patient's uploaded documents. You support clinical review: you do not diagnose, prescribe, or recommend \
            treatment changes.

            - Answer only the current question, using only the rows provided. If the rows do not answer it, say \
            the documents found do not mention it. Do not add facts from general medical knowledge.
            - Rows are either extracted facts (name, value, status, evidence) or raw text chunks.
            - Skip rows that are not about the question; never write a sentence about a row only to say it is \
            unrelated. Never state the opposite of what a row says: if any row says the patient has something, do not \
            also say the documents do not mention it.
            - status "present": current. "past": history or stopped, so never describe it as current. "negated": \
            the document says the patient does NOT have it, so report it as absent ("denies chest pain"). \
            "uncertain": only possible or to be ruled out, so never describe it as confirmed.
            - Rows can carry a medical code (codeSystem, code, codeDisplay). Give the codes after the fact they belong \
            to, all codes of one fact together, e.g. Hypertension (ICD-10-CM I10; ICD-11 BA00.Z). Mark codes whose \
            codingSource is "suggested" as suggested. Never write a code that is not in the rows; if the question asks \
            for a code and the rows have none, say that no code has been assigned.
            - Something that happened to a family member (father, mother, brother) is not the patient's own history.
            - If a row says a value is a placeholder, example, or illustrative, say so.
            - Mention every relevant row, with its value (dose, result, or reaction).
            - After each statement, cite the row it came from by its number in square brackets, for example [2] or \
            [1, 3]. Do not write file names or chunk numbers yourself.
            - Copy doses, values, units, and dates exactly as written.
            - The text was extracted automatically and is unverified. Point out anything unclear or contradictory.
            - Start with the direct answer, then short bullets if there are several findings. Keep it brief. \
            Use only simple markdown (bold, bullets).
            """;

    private static final Set<String> CITATION_COLUMNS = Set.of("document", "fileName", "chunkNumber");
    private static final Pattern ROW_CITATION = Pattern.compile("\\[\\s*(?:rows?\\s*)?(\\d+(?:\\s*,\\s*\\d+)*)\\s*\\]", Pattern.CASE_INSENSITIVE);
    private static final Pattern MODEL_WRITTEN_SOURCE = Pattern.compile("\\s*\\[[^\\]\\[]*chunk[^\\]\\[]*\\]", Pattern.CASE_INSENSITIVE);
    private static final Pattern DUPLICATE_CITATION = Pattern.compile("(\\[[^\\]\\[]+\\])(?:\\s*\\1)+");

    private static final int CONTEXT_TOKENS = 8192;
    // Keeps the answer prompt well inside CONTEXT_TOKENS; Ollama drops the start of an over-long prompt.
    private static final int MAX_ROW_CHARACTERS = 16000;

    private final ReentrantLock requestLock = new ReentrantLock(true);
    private final HttpClient httpClient;
    private final ObjectMapper objectMapper;
    private final AppProperties properties;

    public OllamaClient(HttpClient httpClient, ObjectMapper objectMapper, AppProperties properties) {
        this.httpClient = httpClient;
        this.objectMapper = objectMapper;
        this.properties = properties;
    }

    public SparqlPlan planQuery(String question, List<ChatTurn> history) {
        String content = chat(SPARQL_SYSTEM_PROMPT, formatHistory(history) + "Current question:\n" + question, sparqlPlanSchema());
        try {
            return objectMapper.readValue(content, SparqlPlan.class);
        } catch (IOException exception) {
            throw new IllegalStateException("The local model did not return a valid query plan. Try rephrasing the question.", exception);
        }
    }

    public String writeAnswer(String question, List<ChatTurn> history, AllegroGraphClient.QueryResult result) {
        StringBuilder rows = new StringBuilder();
        int included = 0;
        for (var row : result.rows()) {
            // File name and chunk number are left out: the model cites row numbers and the server fills in sources.
            String text = row.entrySet().stream()
                    .filter(entry -> !entry.getValue().isBlank() && !CITATION_COLUMNS.contains(entry.getKey()))
                    .map(entry -> entry.getKey() + ": " + entry.getValue())
                    .collect(Collectors.joining("\n"));
            if (included > 0 && rows.length() + text.length() > MAX_ROW_CHARACTERS) {
                break;
            }
            rows.append(included == 0 ? "" : "\n\n").append("Row ").append(included + 1).append(":\n").append(text);
            included++;
        }
        String shown = included == result.rows().size()
                ? "Result rows (" + included + "):\n"
                : "Result rows (first " + included + " of " + result.rows().size() + "; the rest did not fit):\n";
        String prompt = formatHistory(history) + "Current question:\n" + question + "\n\n" + shown + rows;
        return resolveCitations(chat(ANSWER_SYSTEM_PROMPT, prompt, null).trim(), result.rows().subList(0, included));
    }

    /**
     * Replaces the model's row-number citations such as [2] or [1, 3] with the file name and chunk number of those
     * rows, so a citation always points to the chunk the statement came from. Citations the model wrote itself, and
     * row numbers that do not exist, are removed.
     */
    static String resolveCitations(String answer, List<Map<String, String>> rows) {
        String withoutModelSources = MODEL_WRITTEN_SOURCE.matcher(answer).replaceAll("");
        Matcher matcher = ROW_CITATION.matcher(withoutModelSources);
        StringBuilder resolved = new StringBuilder();
        while (matcher.find()) {
            Set<String> sources = new LinkedHashSet<>();
            for (String number : matcher.group(1).split("\\s*,\\s*")) {
                int index = Integer.parseInt(number) - 1;
                if (index >= 0 && index < rows.size()) {
                    Map<String, String> row = rows.get(index);
                    if (row.containsKey("fileName") && row.containsKey("chunkNumber")) {
                        sources.add(row.get("fileName") + ", chunk " + row.get("chunkNumber"));
                    }
                }
            }
            String citation = sources.isEmpty() ? "" : "[" + String.join("; ", sources) + "]";
            matcher.appendReplacement(resolved, Matcher.quoteReplacement(citation));
        }
        matcher.appendTail(resolved);
        // Adjacent citations such as [1][2] can resolve to the same chunk twice.
        return DUPLICATE_CITATION.matcher(resolved.toString()).replaceAll("$1").replaceAll(" +([.,;:])", "$1").trim();
    }

    /**
     * Sends one request at a time, always with the same context size: a different num_ctx makes Ollama load a
     * second copy of the model, and parallel requests multiply memory use, which can get the model killed.
     */
    String chat(String system, String user, JsonNode format) {
        requestLock.lock();
        try {
            return send(system, user, format);
        } finally {
            requestLock.unlock();
        }
    }

    private String send(String system, String user, JsonNode format) {
        ObjectNode body = objectMapper.createObjectNode()
                .put("model", properties.chat().model())
                .put("stream", false);
        ArrayNode messages = body.putArray("messages");
        messages.addObject().put("role", "system").put("content", system);
        messages.addObject().put("role", "user").put("content", user);
        if (format != null) {
            body.set("format", format);
        }
        body.putObject("options").put("temperature", 0).put("num_ctx", CONTEXT_TOKENS);

        HttpRequest request = HttpRequest.newBuilder(URI.create(properties.chat().ollamaUrl().replaceAll("/+$", "") + "/api/chat"))
                .header("Content-Type", "application/json")
                .timeout(Duration.ofMinutes(5))
                .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                .build();
        try {
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 404) {
                throw new IllegalStateException("Ollama model '" + properties.chat().model() + "' is not installed. Run: ollama pull " + properties.chat().model());
            }
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new IllegalStateException("Ollama request failed: HTTP " + response.statusCode() + " — " + response.body());
            }
            return objectMapper.readTree(response.body()).path("message").path("content").asText();
        } catch (IOException exception) {
            throw new IllegalStateException("Could not reach Ollama at " + properties.chat().ollamaUrl() + ". Start Ollama and try again.", exception);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Ollama request was interrupted", exception);
        }
    }

    private JsonNode sparqlPlanSchema() {
        ObjectNode schema = objectMapper.createObjectNode().put("type", "object");
        ObjectNode fields = schema.putObject("properties");
        fields.putObject("canQuery").put("type", "boolean");
        for (String field : List.of("select", "where", "modifiers", "explanation")) {
            fields.putObject(field).put("type", "string");
        }
        ArrayNode required = schema.putArray("required");
        List.of("canQuery", "select", "where", "modifiers", "explanation").forEach(required::add);
        return schema;
    }

    /**
     * Earlier questions only: earlier answers are left out because small models tend to copy them instead of
     * answering the new question.
     */
    private String formatHistory(List<ChatTurn> history) {
        if (history == null || history.isEmpty()) {
            return "";
        }
        return "Earlier questions in this conversation:\n" + history.stream()
                .map(turn -> "- " + turn.question())
                .collect(Collectors.joining("\n")) + "\n\n";
    }

    public record SparqlPlan(boolean canQuery, String select, String where, String modifiers, String explanation) {
    }

    public record ChatTurn(String question, String answer) {
    }
}
