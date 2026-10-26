package com.physiciankg.patientkg;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class PatientSparqlBuilderTest {
    private static final String GRAPH = "https://example.org/graph/patients/DEMO-1001";
    private static final String CHUNKS = "?chunk a kg:TextChunk ; kg:partOf ?document ; kg:chunkNumber ?chunkNumber ; kg:text ?chunkText . ?document kg:fileName ?fileName .";

    private final PatientSparqlBuilder builder = new PatientSparqlBuilder(
            new AppProperties("./uploads", 1500, null, new AppProperties.Chat("http://localhost:11434", "qwen2.5:7b", 15)));

    @Test
    void wrapsBodyInPatientGraphAndAddsLimit() {
        String query = builder.build(GRAPH, "?fileName ?chunkNumber ?chunkText",
                CHUNKS + " FILTER(CONTAINS(LCASE(STR(?chunkText)), \"metformin\"))", "ORDER BY ?fileName ?chunkNumber");

        assertThat(query).contains("GRAPH <" + GRAPH + "> {").contains("ORDER BY ?fileName ?chunkNumber").endsWith("LIMIT 15");
    }

    @Test
    void allowsKeywordsInsideSearchTerms() {
        String query = builder.build(GRAPH, "?chunkText", CHUNKS + " FILTER(CONTAINS(LCASE(STR(?chunkText)), \"drop from graph }\"))", "");

        assertThat(query).contains("drop from graph }");
    }

    @Test
    void allowsOptionalGroupsAndAggregates() {
        builder.build(GRAPH, "(COUNT(DISTINCT ?document) AS ?documentCount)", "?document a kg:Document . OPTIONAL { ?document kg:fileName ?fileName }", "");
    }

    @Test
    void rejectsEscapingThePatientGraph() {
        assertThatThrownBy(() -> builder.build(GRAPH, "?text", "?c kg:text ?text } } SELECT ?x WHERE { ?x ?y ?z", ""))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> builder.build(GRAPH, "?text", "?c kg:text ?text } GRAPH ?g { ?c ?p ?o", ""))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> builder.build(GRAPH, "?o", "SERVICE <http://evil.example/sparql> { ?s ?p ?o }", ""))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> builder.build(GRAPH, "?o", "?s ?p ?o # }", ""))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsUpdatesAndModifierInjection() {
        assertThatThrownBy(() -> builder.build(GRAPH, "?o", "?s ?p ?o", "ORDER BY ?o LIMIT 100000"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> builder.build(GRAPH, "?o", "?s ?p ?o", "; DELETE WHERE { ?s ?p ?o }"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> builder.build(GRAPH, "* { ?s ?p ?o }", "?s ?p ?o", ""))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> builder.build(GRAPH, "?o", "?s ?p \"unterminated", ""))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
