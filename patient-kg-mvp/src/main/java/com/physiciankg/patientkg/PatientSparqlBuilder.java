package com.physiciankg.patientkg;

import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * Assembles a read-only SELECT query from model-written parts. The WHERE body is always wrapped in
 * the patient's named graph, so a generated query cannot read another patient's data or modify the store.
 */
@Component
public class PatientSparqlBuilder {
    private static final String PREFIXES = """
            PREFIX kg: <https://example.org/kg/>
            PREFIX xsd: <http://www.w3.org/2001/XMLSchema#>
            """;
    private static final Pattern FORBIDDEN_KEYWORD = Pattern.compile(
            "(?i)(?<![?$:\\w])(GRAPH|SERVICE|FROM|NAMED|PREFIX|BASE|SELECT|CONSTRUCT|DESCRIBE|ASK|WHERE|LIMIT|OFFSET|"
                    + "INSERT|DELETE|LOAD|CLEAR|DROP|CREATE|ADD|MOVE|COPY|WITH|USING)(?![\\w:])");
    private static final Pattern IRI = Pattern.compile("<[^<>\"{}|^`\\\\\\s]*>");
    private static final Pattern MODIFIERS = Pattern.compile("(?i)^((GROUP|ORDER)\\s+BY|HAVING)\\b.*");

    private final AppProperties properties;

    public PatientSparqlBuilder(AppProperties properties) {
        this.properties = properties;
    }

    public String build(String patientGraphUri, String select, String where, String modifiers) {
        String safeSelect = requireClause("select", select, false);
        String safeWhere = requireClause("where", where, true);
        String safeModifiers = modifiers == null ? "" : modifiers.trim();
        if (!safeModifiers.isEmpty()) {
            requireClause("modifiers", safeModifiers, false);
            if (!MODIFIERS.matcher(safeModifiers).matches()) {
                throw new IllegalArgumentException("Generated query modifiers must start with GROUP BY, ORDER BY, or HAVING");
            }
        }

        return PREFIXES + "SELECT " + safeSelect + "\nWHERE {\n  GRAPH <" + patientGraphUri + "> {\n    "
                + safeWhere + "\n  }\n}\n" + (safeModifiers.isEmpty() ? "" : safeModifiers + "\n")
                + "LIMIT " + properties.chat().maxResultRows();
    }

    private String requireClause(String name, String clause, boolean allowGroups) {
        if (clause == null || clause.isBlank()) {
            throw new IllegalArgumentException("Generated query has an empty " + name + " clause");
        }
        String code = IRI.matcher(stripStringLiterals(clause)).replaceAll("<iri>");
        if (code.contains("#")) {
            throw new IllegalArgumentException("Generated query " + name + " clause must not contain comments");
        }
        var keyword = FORBIDDEN_KEYWORD.matcher(code);
        if (keyword.find()) {
            throw new IllegalArgumentException("Generated query " + name + " clause uses a disallowed keyword: " + keyword.group(1).toUpperCase());
        }

        int depth = 0;
        for (char character : code.toCharArray()) {
            if (character == '{') {
                depth++;
            } else if (character == '}') {
                depth--;
            }
            if (depth < 0 || (!allowGroups && depth > 0)) {
                throw new IllegalArgumentException("Generated query " + name + " clause has unbalanced or disallowed braces");
            }
        }
        if (depth != 0) {
            throw new IllegalArgumentException("Generated query " + name + " clause has unbalanced braces");
        }
        return clause.trim();
    }

    /** Replaces "..." and '...' literals with empty ones so keywords inside search terms are not rejected. */
    private String stripStringLiterals(String clause) {
        if (clause.contains("\"\"\"") || clause.contains("'''")) {
            throw new IllegalArgumentException("Generated query must not use long string literals");
        }
        StringBuilder code = new StringBuilder();
        char quote = 0;
        for (int i = 0; i < clause.length(); i++) {
            char character = clause.charAt(i);
            if (quote == 0) {
                if (character == '"' || character == '\'') {
                    quote = character;
                }
                code.append(character);
            } else if (character == '\\') {
                i++;
            } else if (character == quote) {
                quote = 0;
                code.append(character);
            } else if (character == '\n' || character == '\r') {
                throw new IllegalArgumentException("Generated query has an unterminated string literal");
            }
        }
        if (quote != 0) {
            throw new IllegalArgumentException("Generated query has an unterminated string literal");
        }
        return code.toString();
    }
}
