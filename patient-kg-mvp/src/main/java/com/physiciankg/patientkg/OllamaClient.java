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
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;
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
              kg:Procedure, kg:FollowUp. ?status is "present", "negated" (stated absent), or "past".

            Rules:
            - Prefer clinical facts. Always select ?name ?value ?frequency ?date ?status ?evidence ?fileName \
            ?chunkNumber, wrap kg:value, kg:frequency, and kg:date in separate OPTIONAL groups, and join the source \
            with ?fact kg:derivedFrom ?chunk . ?chunk kg:chunkNumber ?chunkNumber ; kg:partOf ?document . \
            ?document kg:fileName ?fileName .
            - Filter facts by class (a kg:Medication) and, when a specific thing is asked about, by name with \
            CONTAINS(LCASE(?name), "word") joined by ||. Use lowercase synonyms, generic and brand drug names, and \
            short stems such as "diabet". Observation names are things like "blood pressure", "hba1c", "weight".
            - Use chunk text search only for questions facts cannot answer (exact wording, what the doctor wrote \
            about something, non-clinical details): select ?fileName ?chunkNumber ?chunkText and filter with \
            CONTAINS(LCASE(STR(?chunkText)), "word").
            - For questions about the files themselves, query kg:Document.
            - Never write PREFIX, SELECT, WHERE, GRAPH, FROM, SERVICE, LIMIT, OFFSET, comments, or update keywords. \
            select and modifiers contain no braces; where uses braces only for OPTIONAL, UNION, or FILTER EXISTS groups.
            - Use earlier conversation turns only to resolve words like "it" or "that medication".
            - If the message is not a question about this patient's documents (e.g. "hello"), set canQuery to false, \
            put a short reply in explanation, and leave the other fields empty.

            Example question: What medications is the patient taking?
            {"canQuery": true,
             "select": "?name ?value ?frequency ?date ?status ?evidence ?fileName ?chunkNumber",
             "where": "?fact a kg:Medication ; kg:name ?name ; kg:status ?status ; kg:evidenceText ?evidence ; kg:derivedFrom ?chunk . OPTIONAL { ?fact kg:value ?value } OPTIONAL { ?fact kg:frequency ?frequency } OPTIONAL { ?fact kg:date ?date } ?chunk kg:chunkNumber ?chunkNumber ; kg:partOf ?document . ?document kg:fileName ?fileName .",
             "modifiers": "ORDER BY ?name",
             "explanation": "Medications extracted from the patient's documents."}

            Example question: What were the blood pressure readings?
            {"canQuery": true,
             "select": "?name ?value ?frequency ?date ?status ?evidence ?fileName ?chunkNumber",
             "where": "?fact a kg:Observation ; kg:name ?name ; kg:status ?status ; kg:evidenceText ?evidence ; kg:derivedFrom ?chunk . OPTIONAL { ?fact kg:value ?value } OPTIONAL { ?fact kg:frequency ?frequency } OPTIONAL { ?fact kg:date ?date } ?chunk kg:chunkNumber ?chunkNumber ; kg:partOf ?document . ?document kg:fileName ?fileName . FILTER(CONTAINS(LCASE(?name), \\"blood pressure\\") || CONTAINS(LCASE(?name), \\"bp\\"))",
             "modifiers": "ORDER BY ?date",
             "explanation": "Blood pressure observations extracted from the patient's documents."}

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

            - Use only the rows provided. If they do not answer the question, say the documents found do not \
            mention it. Do not add facts from general medical knowledge.
            - Rows may be extracted facts (name, value, status, evidence) or raw text chunks. A status of "negated" \
            means the document says it is absent; "past" means history or stopped.
            - After each clinical statement, cite its source as [fileName, chunk N].
            - Copy doses, values, units, and dates exactly as written.
            - The text was extracted automatically and is unverified. Point out anything unclear or contradictory.
            - Start with the direct answer, then short bullets if there are several findings. Keep it brief. \
            Use only simple markdown (bold, bullets).
            """;

    private static final int CONTEXT_TOKENS = 8192;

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
        String content = chat(SPARQL_SYSTEM_PROMPT, formatHistory(history) + "Physician question:\n" + question, sparqlPlanSchema());
        try {
            return objectMapper.readValue(content, SparqlPlan.class);
        } catch (IOException exception) {
            throw new IllegalStateException("The local model did not return a valid query plan. Try rephrasing the question.", exception);
        }
    }

    public String writeAnswer(String question, List<ChatTurn> history, String sparql, AllegroGraphClient.QueryResult result) {
        String rows = result.rows().stream()
                .map(row -> row.entrySet().stream()
                        .map(entry -> entry.getKey() + ": " + entry.getValue())
                        .collect(Collectors.joining("\n")))
                .collect(Collectors.joining("\n---\n"));
        String prompt = formatHistory(history)
                + "Physician question:\n" + question
                + "\n\nSPARQL that was run:\n" + sparql
                + "\n\nResult rows (" + result.rows().size() + "):\n" + rows;
        return chat(ANSWER_SYSTEM_PROMPT, prompt, null).trim();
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

    private String formatHistory(List<ChatTurn> history) {
        if (history == null || history.isEmpty()) {
            return "";
        }
        return "Earlier conversation:\n" + history.stream()
                .map(turn -> "Physician: " + turn.question() + "\nAssistant: " + turn.answer())
                .collect(Collectors.joining("\n\n")) + "\n\n";
    }

    public record SparqlPlan(boolean canQuery, String select, String where, String modifiers, String explanation) {
    }

    public record ChatTurn(String question, String answer) {
    }
}
