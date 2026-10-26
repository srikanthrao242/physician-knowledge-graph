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
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Component;

@Component
public class AllegroGraphClient {
    private static final String KG = "https://example.org/kg/";
    private final HttpClient httpClient;
    private final ObjectMapper objectMapper;
    private final AppProperties properties;

    public AllegroGraphClient(HttpClient httpClient, ObjectMapper objectMapper, AppProperties properties) {
        this.httpClient = httpClient;
        this.objectMapper = objectMapper;
        this.properties = properties;
    }

    public String storeDocument(String patientId, String fileName, List<String> chunks) {
        String documentId = UUID.randomUUID().toString();
        String documentUri = KG + "document/" + documentId;
        String patientUri = KG + "patient/" + patientId;
        String graphUri = properties.allegrograph().graphUri() + "/" + patientId;
        StringBuilder triples = new StringBuilder();

        triples.append("<").append(documentUri).append("> a <").append(KG).append("Document> ; ")
                .append("<").append(KG).append("belongsToPatient> <").append(patientUri).append("> ; ")
                .append("<").append(KG).append("fileName> ").append(literal(fileName)).append(" .\n");

        for (int i = 0; i < chunks.size(); i++) {
            String chunkUri = KG + "chunk/" + documentId + "/" + (i + 1);
            triples.append("<").append(chunkUri).append("> a <").append(KG).append("TextChunk> ; ")
                    .append("<").append(KG).append("belongsToPatient> <").append(patientUri).append("> ; ")
                    .append("<").append(KG).append("partOf> <").append(documentUri).append("> ; ")
                    .append("<").append(KG).append("chunkNumber> ").append(i + 1).append(" ; ")
                    .append("<").append(KG).append("text> ").append(literal(chunks.get(i))).append(" .\n");
        }

        executeUpdate("INSERT DATA { GRAPH <" + graphUri + "> { " + triples + " } }");
        return documentId;
    }

    public List<SearchMatch> searchPatientText(String patientId, String text) {
        String graphUri = properties.allegrograph().graphUri() + "/" + patientId;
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

    private void executeUpdate(String update) {
        sendForm("update", update, "application/sparql-results+json");
    }

    private JsonNode executeQuery(String query) throws IOException {
        String response = sendForm("query", query, "application/sparql-results+json");
        return objectMapper.readTree(response);
    }

    private String sendForm(String parameterName, String statement, String accept) {
        String form = parameterName + "=" + URLEncoder.encode(statement, StandardCharsets.UTF_8);
        HttpRequest.Builder request = HttpRequest.newBuilder(endpointUri())
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("Accept", accept)
                .POST(HttpRequest.BodyPublishers.ofString(form));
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

    private String literal(String value) {
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "") + "\"";
    }

    public record SearchMatch(String documentUri, String fileName, int chunkNumber, String text) {
    }
}
