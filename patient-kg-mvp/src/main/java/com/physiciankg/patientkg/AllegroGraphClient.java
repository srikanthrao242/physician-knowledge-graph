package com.physiciankg.patientkg;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Component;

@Component
public class AllegroGraphClient {
    static final String KG = "https://example.org/kg/";
    private final HttpClient httpClient;
    private final ObjectMapper objectMapper;
    private final AppProperties properties;

    public AllegroGraphClient(HttpClient httpClient, ObjectMapper objectMapper, AppProperties properties) {
        this.httpClient = httpClient;
        this.objectMapper = objectMapper;
        this.properties = properties;
    }

    public String storeDocument(String patientId, String fileName, Optional<LocalDate> documentDate, List<String> chunks) {
        String documentId = UUID.randomUUID().toString();
        String documentUri = KG + "document/" + documentId;
        String patientUri = KG + "patient/" + patientId;
        String graphUri = patientGraphUri(patientId);
        StringBuilder triples = new StringBuilder();

        triples.append("<").append(documentUri).append("> a <").append(KG).append("Document> ; ")
                .append("<").append(KG).append("belongsToPatient> <").append(patientUri).append("> ; ")
                .append("<").append(KG).append("fileName> ").append(literal(fileName)).append(" .\n");
        documentDate.ifPresent(date -> triples.append(documentDateTriple(documentUri, date)));

        for (int i = 0; i < chunks.size(); i++) {
            String chunkUri = chunkUri(documentId, i + 1);
            triples.append("<").append(chunkUri).append("> a <").append(KG).append("TextChunk> ; ")
                    .append("<").append(KG).append("belongsToPatient> <").append(patientUri).append("> ; ")
                    .append("<").append(KG).append("partOf> <").append(documentUri).append("> ; ")
                    .append("<").append(KG).append("chunkNumber> ").append(i + 1).append(" ; ")
                    .append("<").append(KG).append("text> ").append(literal(chunks.get(i))).append(" .\n");
        }

        executeUpdate("INSERT DATA { GRAPH <" + graphUri + "> { " + triples + " } }");
        return documentId;
    }

    public static String chunkUri(String documentId, int chunkNumber) {
        return KG + "chunk/" + documentId + "/" + chunkNumber;
    }

    private static String documentDateTriple(String documentUri, LocalDate date) {
        return "<" + documentUri + "> <" + KG + "documentDate> \"" + date + "\"^^<http://www.w3.org/2001/XMLSchema#date> .\n";
    }

    public void storeDocumentDate(String patientId, String documentUri, LocalDate date) {
        executeUpdate("INSERT DATA { GRAPH <" + patientGraphUri(patientId) + "> { " + documentDateTriple(documentUri, date) + " } }");
    }

    /** The chunks of documents without a date, in reading order, e.g. documents uploaded before dates were stored. */
    public QueryResult chunksOfUndatedDocuments(String patientId) {
        return select("""
                PREFIX kg: <https://example.org/kg/>
                SELECT ?document ?chunkText
                WHERE {
                  GRAPH <%s> {
                    ?document a kg:Document .
                    FILTER NOT EXISTS { ?document kg:documentDate ?date }
                    ?chunk kg:partOf ?document ; kg:chunkNumber ?chunkNumber ; kg:text ?chunkText .
                  }
                }
                ORDER BY ?document ?chunkNumber
                """.formatted(patientGraphUri(patientId)));
    }

    /** The date of each of the patient's documents that has one, by file name. */
    public Map<String, String> documentDates(String patientId) {
        Map<String, String> dates = new LinkedHashMap<>();
        select("""
                PREFIX kg: <https://example.org/kg/>
                SELECT ?fileName ?documentDate
                WHERE { GRAPH <%s> { ?document a kg:Document ; kg:fileName ?fileName ; kg:documentDate ?documentDate } }
                """.formatted(patientGraphUri(patientId)))
                .rows().forEach(row -> dates.put(row.get("fileName"), row.get("documentDate")));
        return dates;
    }

    /**
     * Stores candidate facts extracted from one chunk, each linked to its source chunk and evidence quote,
     * and marks the chunk as processed so a backfill does not extract it again. Nothing is written if the chunk
     * no longer exists, e.g. because its document was replaced while extraction was running.
     */
    public void storeFacts(String patientId, String chunkUri, List<ClinicalFactExtractor.ClinicalFact> facts, String extractedBy) {
        String patientUri = KG + "patient/" + patientId;
        String now = "\"" + Instant.now() + "\"^^<http://www.w3.org/2001/XMLSchema#dateTime>";
        StringBuilder triples = new StringBuilder();
        for (ClinicalFactExtractor.ClinicalFact fact : facts) {
            String factUri = KG + "fact/" + UUID.randomUUID();
            triples.append("<").append(factUri).append("> a <").append(KG).append("ClinicalFact>, <").append(KG).append(fact.type()).append("> ; ")
                    .append("<").append(KG).append("factType> ").append(literal(fact.type())).append(" ; ")
                    .append("<").append(KG).append("belongsToPatient> <").append(patientUri).append("> ; ")
                    .append("<").append(KG).append("name> ").append(literal(fact.name())).append(" ; ");
            appendOptional(triples, "value", fact.value());
            appendOptional(triples, "frequency", fact.frequency());
            appendOptional(triples, "date", fact.date());
            triples.append("<").append(KG).append("status> ").append(literal(fact.status())).append(" ; ")
                    .append("<").append(KG).append("evidenceText> ").append(literal(fact.evidence())).append(" ; ")
                    .append("<").append(KG).append("derivedFrom> <").append(chunkUri).append("> ; ")
                    .append("<").append(KG).append("verificationStatus> <").append(KG).append("Unverified> ; ")
                    .append("<").append(KG).append("extractedBy> ").append(literal(extractedBy)).append(" ; ")
                    .append("<").append(KG).append("extractedAt> ").append(now).append(" .\n")
                    .append("<").append(patientUri).append("> <").append(KG).append("has").append(fact.type()).append("> <").append(factUri).append("> .\n");
        }
        triples.append("<").append(chunkUri).append("> <").append(KG).append("factsExtractedAt> ").append(now).append(" .\n");
        String graphUri = patientGraphUri(patientId);
        executeUpdate("INSERT { GRAPH <" + graphUri + "> { " + triples + " } } WHERE { GRAPH <" + graphUri + "> { <"
                + chunkUri + "> a <" + KG + "TextChunk> } }");
    }

    /**
     * Stores the codes assigned to a chunk's facts, each as a kg:Coding linked from its fact, and marks the chunk as
     * coded so a retry does not code it again. Nothing is written if the chunk no longer exists.
     */
    public void storeCodings(String patientId, String chunkUri, List<ClinicalCoder.Coding> codings, String codedBy) {
        String now = "\"" + Instant.now() + "\"^^<http://www.w3.org/2001/XMLSchema#dateTime>";
        StringBuilder triples = new StringBuilder();
        for (ClinicalCoder.Coding coding : codings) {
            String codingUri = KG + "coding/" + UUID.randomUUID();
            triples.append("<").append(coding.factUri()).append("> <").append(KG).append("hasCoding> <").append(codingUri).append("> .\n")
                    .append("<").append(codingUri).append("> a <").append(KG).append("Coding> ; ")
                    .append("<").append(KG).append("code> <").append(TerminologyLoader.codeUri(coding.system(), coding.code())).append("> ; ")
                    .append("<").append(KG).append("codeSystem> ").append(literal(coding.system().label)).append(" ; ")
                    .append("<").append(KG).append("codeSystemVersion> ").append(literal(coding.version())).append(" ; ")
                    .append("<").append(KG).append("codeValue> ").append(literal(coding.code())).append(" ; ")
                    .append("<").append(KG).append("display> ").append(literal(coding.display())).append(" ; ")
                    .append("<").append(KG).append("codingSource> ").append(literal(coding.source())).append(" ; ")
                    .append("<").append(KG).append("confidence> ").append(literal(coding.confidence())).append(" ; ")
                    .append("<").append(KG).append("verificationStatus> <").append(KG).append("Unverified> ; ")
                    .append("<").append(KG).append("codedBy> ").append(literal(codedBy)).append(" ; ")
                    .append("<").append(KG).append("codedAt> ").append(now).append(" .\n");
        }
        triples.append("<").append(chunkUri).append("> <").append(KG).append("codesAssignedAt> ").append(now).append(" .\n");
        String graphUri = patientGraphUri(patientId);
        executeUpdate("INSERT { GRAPH <" + graphUri + "> { " + triples + " } } WHERE { GRAPH <" + graphUri + "> { <"
                + chunkUri + "> a <" + KG + "TextChunk> } }");
    }

    /** The chunk's text and its facts (one row per fact; a chunk without facts gives one row without ?fact). */
    public QueryResult factsForCoding(String patientId, String chunkUri) {
        return select("""
                PREFIX kg: <https://example.org/kg/>
                SELECT ?chunk ?chunkText ?fact ?type ?name ?value ?status ?evidence
                WHERE {
                  GRAPH <%s> {
                    BIND(<%s> AS ?chunk)
                    ?chunk kg:text ?chunkText .
                    OPTIONAL { ?fact kg:derivedFrom ?chunk ; kg:factType ?type ; kg:name ?name ; kg:status ?status ;
                                     kg:evidenceText ?evidence . OPTIONAL { ?fact kg:value ?value } }
                  }
                }
                """.formatted(patientGraphUri(patientId), chunkUri));
    }

    /** Chunks whose facts were extracted but not yet coded, e.g. because no code systems were loaded at the time. */
    public QueryResult chunksWithoutCodes(String patientId) {
        return select("""
                PREFIX kg: <https://example.org/kg/>
                SELECT ?chunk ?chunkText
                WHERE {
                  GRAPH <%s> {
                    ?chunk a kg:TextChunk ; kg:text ?chunkText ; kg:factsExtractedAt ?extractedAt .
                    FILTER NOT EXISTS { ?chunk kg:codesAssignedAt ?codedAt }
                  }
                }
                """.formatted(patientGraphUri(patientId)));
    }

    /** The current loaded version of each code system, from the terminology metadata graph. */
    public QueryResult currentTerminology() {
        return select("""
                PREFIX kg: <https://example.org/kg/>
                SELECT ?system ?version ?graph
                WHERE { GRAPH <%s> { ?v a kg:CodeSystemVersion ; kg:codeSystem ?system ; kg:version ?version ;
                                         kg:graph ?graph ; kg:current true } }
                """.formatted(TerminologyLoader.GRAPH_BASE));
    }

    /**
     * Deletes the patient's documents with this file name, with their chunks, the facts extracted from them, and
     * the codes assigned to those facts, so uploading the same file again replaces it instead of duplicating it.
     */
    public void deleteDocumentsNamed(String patientId, String fileName) {
        String graphUri = patientGraphUri(patientId);
        String documents = "?document a kg:Document ; kg:fileName " + literal(fileName) + " .";
        executeUpdate("""
                PREFIX kg: <https://example.org/kg/>
                DELETE { GRAPH <%1$s> { ?coding ?p ?o } }
                WHERE { GRAPH <%1$s> { %2$s ?chunk kg:partOf ?document . ?fact kg:derivedFrom ?chunk ; kg:hasCoding ?coding .
                                       ?coding ?p ?o } };
                DELETE { GRAPH <%1$s> { ?owner ?link ?fact . ?fact ?p ?o } }
                WHERE { GRAPH <%1$s> { %2$s ?chunk kg:partOf ?document . ?fact kg:derivedFrom ?chunk ; ?p ?o .
                                       OPTIONAL { ?owner ?link ?fact } } };
                DELETE { GRAPH <%1$s> { ?chunk ?p ?o } }
                WHERE { GRAPH <%1$s> { %2$s ?chunk kg:partOf ?document ; ?p ?o } };
                DELETE { GRAPH <%1$s> { ?document ?p ?o } }
                WHERE { GRAPH <%1$s> { %2$s ?document ?p ?o } }
                """.formatted(graphUri, documents));
    }

    /** Chunks stored before fact extraction existed, or whose extraction failed. */
    public QueryResult chunksWithoutFacts(String patientId) {
        return select("""
                PREFIX kg: <https://example.org/kg/>
                SELECT ?chunk ?chunkText
                WHERE {
                  GRAPH <%s> {
                    ?chunk a kg:TextChunk ; kg:text ?chunkText .
                    FILTER NOT EXISTS { ?chunk kg:factsExtractedAt ?extractedAt }
                  }
                }
                """.formatted(patientGraphUri(patientId)));
    }

    private void appendOptional(StringBuilder triples, String predicate, String value) {
        if (value != null && !value.isBlank()) {
            triples.append("<").append(KG).append(predicate).append("> ").append(literal(value)).append(" ; ");
        }
    }

    public List<SearchMatch> searchPatientText(String patientId, String text) {
        String graphUri = patientGraphUri(patientId);
        String patientUri = KG + "patient/" + patientId;
        String query = """
                PREFIX kg: <https://example.org/kg/>
                SELECT ?document ?fileName ?chunkNumber ?chunkText
                WHERE {
                  GRAPH <%s> {
                    ?chunk a kg:TextChunk ;
                           kg:belongsToPatient <%s> ;
                           kg:partOf ?document ;
                           kg:chunkNumber ?chunkNumber ;
                           kg:text ?chunkText .
                    ?document kg:fileName ?fileName .
                    FILTER(CONTAINS(LCASE(STR(?chunkText)), LCASE(%s)))
                  }
                }
                ORDER BY ?document ?chunkNumber
                LIMIT 50
                """.formatted(graphUri, patientUri, literal(text));

        try {
            JsonNode bindings = executeQuery(query).path("results").path("bindings");
            List<SearchMatch> matches = new ArrayList<>();
            for (JsonNode binding : bindings) {
                matches.add(new SearchMatch(
                        binding.path("document").path("value").asText(),
                        binding.path("fileName").path("value").asText(),
                        binding.path("chunkNumber").path("value").asInt(),
                        binding.path("chunkText").path("value").asText()));
            }
            return matches;
        } catch (IOException exception) {
            throw new IllegalStateException("AllegroGraph returned invalid JSON", exception);
        }
    }

    public String patientGraphUri(String patientId) {
        return properties.allegrograph().graphUri() + "/" + patientId;
    }

    /** Runs a SELECT query that has already been checked by {@link PatientSparqlBuilder}. */
    public QueryResult select(String query) {
        try {
            JsonNode response = executeQuery(query);
            List<String> variables = new ArrayList<>();
            response.path("head").path("vars").forEach(variable -> variables.add(variable.asText()));
            List<Map<String, String>> rows = new ArrayList<>();
            for (JsonNode binding : response.path("results").path("bindings")) {
                Map<String, String> row = new LinkedHashMap<>();
                for (String variable : variables) {
                    JsonNode value = binding.path(variable);
                    if (!value.isMissingNode()) {
                        row.put(variable, value.path("value").asText());
                    }
                }
                rows.add(row);
            }
            return new QueryResult(variables, rows);
        } catch (IOException exception) {
            throw new IllegalStateException("AllegroGraph returned invalid JSON", exception);
        }
    }

    /** Adds N-Quads with AllegroGraph's statements endpoint, which is far faster than SPARQL INSERT for bulk loads. */
    public void addNQuads(String nquads) {
        send(HttpRequest.newBuilder(repositoryUri("/statements"))
                .header("Content-Type", "text/x-nquads")
                .POST(HttpRequest.BodyPublishers.ofString(nquads, StandardCharsets.UTF_8)));
    }

    public void dropGraph(String graphUri) {
        executeUpdate("DROP SILENT GRAPH <" + graphUri + ">");
    }

    public void update(String update) {
        executeUpdate(update);
    }

    /**
     * Creates a free-text index over the literals of these predicates, with English stemming, unless an index with
     * this name already exists. AllegroGraph keeps the index up to date as statements are added.
     */
    public boolean ensureFreetextIndex(String name, List<String> predicateUris) {
        try {
            JsonNode existing = objectMapper.readTree(send(HttpRequest.newBuilder(repositoryUri("/freetext/indices"))
                    .header("Accept", "application/json").GET()));
            for (JsonNode index : existing) {
                if (index.asText().equals(name)) {
                    return false;
                }
            }
        } catch (IOException exception) {
            throw new IllegalStateException("AllegroGraph returned invalid JSON", exception);
        }
        StringBuilder query = new StringBuilder("?wordFilter=stem.english&minimumWordSize=2");
        predicateUris.forEach(predicate -> query.append("&predicate=").append(URLEncoder.encode("<" + predicate + ">", StandardCharsets.UTF_8)));
        send(HttpRequest.newBuilder(repositoryUri("/freetext/indices/" + URLEncoder.encode(name, StandardCharsets.UTF_8) + query))
                .PUT(HttpRequest.BodyPublishers.noBody()));
        return true;
    }

    private void executeUpdate(String update) {
        sendForm("update", update, "application/sparql-results+json");
    }

    private JsonNode executeQuery(String query) throws IOException {
        String response = sendForm("query", query, "application/sparql-results+json");
        return objectMapper.readTree(response);
    }

    private String sendForm(String parameterName, String statement, String accept) {
        String form = parameterName + "=" + URLEncoder.encode(statement, StandardCharsets.UTF_8);
        return send(HttpRequest.newBuilder(endpointUri())
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("Accept", accept)
                .POST(HttpRequest.BodyPublishers.ofString(form)));
    }

    private String send(HttpRequest.Builder request) {
        addBasicAuthentication(request);
        try {
            HttpResponse<String> response = httpClient.send(request.build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new IllegalStateException("AllegroGraph request failed: HTTP " + response.statusCode() + " — " + response.body());
            }
            return response.body();
        } catch (IOException exception) {
            throw new IllegalStateException("Could not connect to AllegroGraph", exception);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("AllegroGraph request was interrupted", exception);
        }
    }

    private void addBasicAuthentication(HttpRequest.Builder request) {
        String username = properties.allegrograph().username();
        if (username != null && !username.isBlank()) {
            String token = Base64.getEncoder().encodeToString((username + ":" + properties.allegrograph().password()).getBytes(StandardCharsets.UTF_8));
            request.header("Authorization", "Basic " + token);
        }
    }

    private URI endpointUri() {
        String endpoint = properties.allegrograph().sparqlEndpoint().trim();
        if (endpoint.length() >= 2 && ((endpoint.startsWith("\"") && endpoint.endsWith("\""))
                || (endpoint.startsWith("'") && endpoint.endsWith("'")))) {
            endpoint = endpoint.substring(1, endpoint.length() - 1);
        }
        try {
            return URI.create(endpoint);
        } catch (IllegalArgumentException exception) {
            throw new IllegalStateException("Invalid AGRAPH_SPARQL_ENDPOINT. Use http://host:port/catalogs/catalog/repositories/repository/sparql without surrounding quotes.", exception);
        }
    }

    /** The repository's REST URL plus path, e.g. …/repositories/patient-kg/statements, derived from the SPARQL endpoint. */
    private URI repositoryUri(String path) {
        String endpoint = endpointUri().toString();
        if (!endpoint.endsWith("/sparql")) {
            throw new IllegalStateException("AGRAPH_SPARQL_ENDPOINT must end with /sparql, e.g. http://host:10035/repositories/patient-kg/sparql");
        }
        return URI.create(endpoint.substring(0, endpoint.length() - "/sparql".length()) + path);
    }

    static String literal(String value) {
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "") + "\"";
    }

    public record QueryResult(List<String> variables, List<Map<String, String>> rows) {
    }

    public record SearchMatch(String documentUri, String fileName, int chunkNumber, String text) {
    }
}
