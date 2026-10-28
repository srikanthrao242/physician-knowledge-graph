package com.physiciankg.patientkg;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Loads code-system releases into AllegroGraph, one named graph per system and version, e.g.
 * graph/terminology/loinc/2.83. Reloading a version replaces its graph. A version becomes current only after its
 * code count and spot-check codes are verified. Patient chat never reads these graphs; the coding stage does.
 */
@Component
public class TerminologyLoader {
    static final String GRAPH_BASE = "https://example.org/graph/terminology";
    static final String CODE_BASE = "https://example.org/code/";
    static final String FREETEXT_INDEX = "terminology";
    private static final String KG = AllegroGraphClient.KG;
    private static final String XSD = "http://www.w3.org/2001/XMLSchema#";
    private static final int BATCH_STATEMENTS = 50_000;
    private static final Logger log = LoggerFactory.getLogger(TerminologyLoader.class);

    private final AllegroGraphClient allegroGraphClient;
    private final TerminologyProperties properties;

    public TerminologyLoader(AllegroGraphClient allegroGraphClient, TerminologyProperties properties) {
        this.allegroGraphClient = allegroGraphClient;
        this.properties = properties;
    }

    public void load(List<CodeSystem> systems) throws IOException {
        Path root = Path.of(properties.root()).toAbsolutePath().normalize();
        if (allegroGraphClient.ensureFreetextIndex(FREETEXT_INDEX, List.of(KG + "display", KG + "shortDisplay", KG + "synonym"))) {
            log.info("Created free-text index '{}'", FREETEXT_INDEX);
        }
        for (CodeSystem system : systems) {
            load(system, root);
        }
    }

    private void load(CodeSystem system, Path root) throws IOException {
        long started = System.currentTimeMillis();
        TerminologyParsers.Source source = TerminologyParsers.locate(system, root);
        List<TerminologyParsers.TerminologyCode> codes = TerminologyParsers.parse(system, source.file());
        String graph = graphUri(system, source.version());
        log.info("{} {}: parsed {} codes from {}", system.label, source.version(), codes.size(), root.relativize(source.file()));

        allegroGraphClient.dropGraph(graph);
        StringBuilder batch = new StringBuilder();
        int statements = 0;
        int total = 0;
        for (TerminologyParsers.TerminologyCode code : codes) {
            statements += appendCode(batch, system, graph, code);
            if (statements >= BATCH_STATEMENTS) {
                allegroGraphClient.addNQuads(batch.toString());
                total += statements;
                batch.setLength(0);
                statements = 0;
            }
        }
        if (statements > 0) {
            allegroGraphClient.addNQuads(batch.toString());
            total += statements;
        }

        verify(system, graph, codes.size());
        markCurrent(system, source, graph, codes.size());
        log.info("{} {}: loaded {} codes ({} statements) into <{}> in {} s", system.label, source.version(), codes.size(),
                total, graph, (System.currentTimeMillis() - started) / 1000);
    }

    static String graphUri(CodeSystem system, String version) {
        return GRAPH_BASE + "/" + system.key + "/" + version;
    }

    static String codeUri(CodeSystem system, String code) {
        return CODE_BASE + system.key + "/" + code;
    }

    /** Appends one code's statements as N-Quads and returns how many were added. */
    static int appendCode(StringBuilder out, CodeSystem system, String graph, TerminologyParsers.TerminologyCode code) {
        if (!code.code().matches("[A-Za-z0-9.\\-]+")) {
            throw new IllegalArgumentException(system.label + " code with unexpected characters: '" + code.code() + "'");
        }
        String subject = "<" + codeUri(system, code.code()) + ">";
        String context = " <" + graph + "> .\n";
        int before = out.length();
        out.append(subject).append(" <http://www.w3.org/1999/02/22-rdf-syntax-ns#type> <").append(KG).append("Code>").append(context);
        quad(out, subject, "codeSystem", AllegroGraphClient.literal(system.label), context);
        quad(out, subject, "codeSystemUri", "<" + system.systemUri + ">", context);
        quad(out, subject, "codeValue", AllegroGraphClient.literal(code.code()), context);
        quad(out, subject, "display", AllegroGraphClient.literal(code.display()), context);
        if (code.shortDisplay() != null && !code.shortDisplay().isBlank() && !code.shortDisplay().equals(code.display())) {
            quad(out, subject, "shortDisplay", AllegroGraphClient.literal(code.shortDisplay()), context);
        }
        if (code.billable() != null) {
            quad(out, subject, "billable", "\"" + code.billable() + "\"^^<" + XSD + "boolean>", context);
        }
        if (code.parent() != null) {
            quad(out, subject, "parent", "<" + codeUri(system, code.parent()) + ">", context);
        }
        if (code.sameAs() != null) {
            out.append(subject).append(" <http://www.w3.org/2002/07/owl#sameAs> <").append(code.sameAs()).append(">").append(context);
        }
        code.synonyms().forEach(synonym -> quad(out, subject, "synonym", AllegroGraphClient.literal(synonym), context));
        for (Map.Entry<String, String> attribute : code.attributes().entrySet()) {
            quad(out, subject, attribute.getKey(), AllegroGraphClient.literal(attribute.getValue()), context);
        }
        return (int) out.substring(before).chars().filter(c -> c == '\n').count();
    }

    private static void quad(StringBuilder out, String subject, String predicate, String object, String context) {
        out.append(subject).append(" <").append(KG).append(predicate).append("> ").append(object).append(context);
    }

    private void verify(CodeSystem system, String graph, int expected) {
        String values = String.join(" ", system.spotChecks.stream().map(AllegroGraphClient::literal).toList());
        var counts = allegroGraphClient.select("""
                PREFIX kg: <%s>
                SELECT (COUNT(?code) AS ?codes) WHERE { GRAPH <%s> { ?code a kg:Code } }
                """.formatted(KG, graph)).rows();
        int loaded = counts.isEmpty() ? 0 : Integer.parseInt(counts.get(0).getOrDefault("codes", "0"));
        if (loaded != expected) {
            throw new IllegalStateException(system.label + ": expected " + expected + " codes in <" + graph + "> but found " + loaded);
        }
        var found = allegroGraphClient.select("""
                PREFIX kg: <%s>
                SELECT ?value WHERE { GRAPH <%s> { ?code kg:codeValue ?value } VALUES ?value { %s } }
                """.formatted(KG, graph, values)).rows().stream().map(row -> row.get("value")).toList();
        List<String> missing = system.spotChecks.stream().filter(code -> !found.contains(code)).toList();
        if (!missing.isEmpty()) {
            throw new IllegalStateException(system.label + ": spot-check codes missing after load: " + missing);
        }
    }

    /** Records the loaded version in the terminology metadata graph and makes it the system's only current version. */
    private void markCurrent(CodeSystem system, TerminologyParsers.Source source, String graph, int codeCount) throws IOException {
        String version = "<https://example.org/codesystem/" + system.key + "/" + source.version() + ">";
        String label = AllegroGraphClient.literal(system.label);
        allegroGraphClient.update("""
                PREFIX kg: <%1$s>
                PREFIX xsd: <%2$s>
                DELETE { GRAPH <%3$s> { ?version kg:current ?current } }
                WHERE { GRAPH <%3$s> { ?version kg:codeSystem %4$s ; kg:current ?current } };
                DELETE WHERE { GRAPH <%3$s> { %5$s ?p ?o } };
                INSERT DATA { GRAPH <%3$s> {
                  %5$s a kg:CodeSystemVersion ; kg:codeSystem %4$s ; kg:codeSystemUri <%6$s> ;
                    kg:version %7$s ; kg:graph <%8$s> ; kg:codeCount %9$d ;
                    kg:sourceFile %10$s ; kg:sourceSha256 %11$s ;
                    kg:loadedAt "%12$s"^^xsd:dateTime ; kg:current true .
                } }
                """.formatted(KG, XSD, GRAPH_BASE, label, version, system.systemUri,
                AllegroGraphClient.literal(source.version()), graph, codeCount,
                AllegroGraphClient.literal(source.file().getFileName().toString()),
                AllegroGraphClient.literal(sha256(source.file())), Instant.now()));
    }

    private static String sha256(Path file) throws IOException {
        try (InputStream input = new DigestInputStream(Files.newInputStream(file), MessageDigest.getInstance("SHA-256"))) {
            input.transferTo(OutputStream.nullOutputStream());
            return HexFormat.of().formatHex(((DigestInputStream) input).getMessageDigest().digest());
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }
}
