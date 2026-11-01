package com.physiciankg.patientkg;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;

/**
 * Assigns medical codes to a chunk's clinical facts using the code systems loaded by {@link TerminologyLoader}.
 * Per fact and code system: a code written next to the fact in the document is used if it exists; otherwise the
 * fact name is searched in the code system's free-text index and the local LLM picks one of those candidates or none.
 * The LLM can only choose among real candidate codes (a JSON-schema enum), so it cannot invent a code. Negated and
 * uncertain facts are never coded. Decisions are cached by code system and fact name, so a term is worked out once.
 */
@Service
public class ClinicalCoder {
    static final Map<String, List<CodeSystem>> SYSTEMS_BY_FACT_TYPE = Map.of(
            "Condition", List.of(CodeSystem.ICD10CM, CodeSystem.ICD11),
            "Procedure", List.of(CodeSystem.ICD10PCS, CodeSystem.HCPCS),
            "Observation", List.of(CodeSystem.LOINC));
    static final Set<String> CODED_STATUSES = Set.of("present", "past");
    static final List<String> CONFIDENCES = List.of("high", "medium", "low");
    static final String NONE = "NONE";
    private static final int CANDIDATES = 8;
    /**
     * Free-text matches come back unordered, so a common word like "hypertension" needs a large result set for the
     * general code to be among them; ranking then happens here.
     */
    private static final int SEARCH_LIMIT = 500;
    /** Words left out of searches: grammar, and severity or laterality words that match unrelated codes. */
    private static final Set<String> STOP_WORDS = Set.of("of", "the", "and", "with", "in", "on", "to", "for", "a", "an",
            "by", "at", "or", "is", "was", "per", "level", "test", "result", "results", "value", "history", "mild",
            "moderate", "severe", "increased", "decreased", "both", "slight", "new", "worsening", "ongoing", "recent",
            "known", "possible", "bilateral");
    /** Title words of the general code for a condition, preferred when candidates match the fact equally well. */
    private static final Set<String> GENERAL_WORDS = Set.of("essential", "primary", "unspecified", "nos");
    /** How many characters may separate a fact's evidence from a code written after it, e.g. "Hypertension, not at goal (ICD-10: I10)". */
    private static final int MAX_GAP_BEFORE_WRITTEN_CODE = 20;
    /** A code written in the document counts only right after its label, e.g. "ICD-10: E11.9" or "LOINC 4548-4". */
    private static final Map<CodeSystem, Pattern> WRITTEN_CODES = Map.of(
            CodeSystem.ICD10CM, Pattern.compile("(?i)\\bICD[- ]?10(?:[- ]?CM)?(?:\\s+code)?\\s*[:#]?\\s*([A-TV-Z]\\d[0-9A-Z](?:\\.[0-9A-Z]{1,4})?)\\b"),
            CodeSystem.ICD11, Pattern.compile("(?i)\\bICD[- ]?11(?:\\s+code)?\\s*[:#]?\\s*([0-9A-Z]{4}(?:\\.[0-9A-Z]{1,2})?)\\b"),
            CodeSystem.ICD10PCS, Pattern.compile("(?i)\\b(?:ICD[- ]?10[- ]?)?PCS(?:\\s+code)?\\s*[:#]?\\s*([0-9A-HJ-NP-Z]{7})\\b"),
            CodeSystem.HCPCS, Pattern.compile("(?i)\\bHCPCS(?:\\s+code)?\\s*[:#]?\\s*([A-V]\\d{4})\\b"),
            CodeSystem.LOINC, Pattern.compile("(?i)\\bLOINC(?:\\s+code)?\\s*[:#]?\\s*(\\d{1,6}-\\d)\\b"));

    private static final String SELECT_PROMPT = """
            You assign medical codes to clinical facts from a physician's note. Reply with JSON only.

            Each numbered item has one fact and candidate codes from one code system. For each item choose the one \
            candidate code that means the same as the fact, or "NONE" if no candidate fits.

            Rules:
            - Choose only a code listed under that item. Never write any other code.
            - The code must not say more than the fact and its evidence: no cause, complication, stage, type, body \
            side, or episode that they do not state. Prefer an "unspecified" code to guessing detail.
            - Do not choose codes about pregnancy, childbirth, newborns, or family history unless the fact says so.
            - Lab tests (LOINC): if candidates differ only by a method or specimen that the evidence does not state, \
            choose the most common general one and give confidence "low".
            - confidence: "high" when the code clearly means the fact, "medium" when it is the closest reasonable \
            match, "low" when unsure. Low-confidence choices are not stored, so choose "NONE" rather than a code that \
            only shares a word with the fact.
            - Return one entry for every item.
            """;

    private static final String SEARCH_TERMS_PROMPT = """
            Give search words to find each clinical fact in a medical code system's official vocabulary. Reply with \
            JSON only.

            The code systems use formal terms, not abbreviations or everyday words:
            - ICD-10-PCS names procedures by root operation and body part: "Resection of Appendix" (appendectomy), \
            "Excision of Gallbladder", "Inspection of Heart", "Introduction of Serum, Toxoid and Vaccine".
            - HCPCS describes services and supplies: "Administration of influenza virus vaccine".
            - LOINC names a test by what is measured and the specimen: "Hemoglobin A1c Blood", "Creatinine Serum", \
            "Cholesterol in LDL", "Systolic blood pressure".
            - ICD-10-CM and ICD-11 name diseases in full: "essential hypertension", "chronic kidney disease stage 3a".

            For each item return 1 to 3 alternative search phrases of 1 to 4 words, without abbreviations.
            """;

    private final AllegroGraphClient allegroGraphClient;
    private final OllamaClient ollamaClient;
    private final ObjectMapper objectMapper;
    private final Map<String, Optional<Decision>> cache = new ConcurrentHashMap<>();

    public ClinicalCoder(AllegroGraphClient allegroGraphClient, OllamaClient ollamaClient, ObjectMapper objectMapper) {
        this.allegroGraphClient = allegroGraphClient;
        this.ollamaClient = ollamaClient;
        this.objectMapper = objectMapper;
    }

    public record FactToCode(String factUri, String type, String name, String value, String status, String evidence) {
    }

    public record Coding(String factUri, CodeSystem system, String version, String code, String display, String source,
                         String confidence) {
    }

    record Candidate(String code, String display) {
    }

    private record Decision(String code, String display, String confidence) {
    }

    /** A code system version that is loaded and current. */
    record LoadedSystem(CodeSystem system, String version, String graph) {
    }

    /** One fact and one code system that still needs a decision. */
    private static final class Item {
        final FactToCode fact;
        final LoadedSystem system;
        List<Candidate> candidates = List.of();

        Item(FactToCode fact, LoadedSystem system) {
            this.fact = fact;
            this.system = system;
        }
    }

    /** The current version of each loaded code system; empty when no terminology has been loaded. */
    public Map<CodeSystem, LoadedSystem> loadedSystems() {
        Map<CodeSystem, LoadedSystem> loaded = new EnumMap<>(CodeSystem.class);
        for (Map<String, String> row : allegroGraphClient.currentTerminology().rows()) {
            for (CodeSystem system : CodeSystem.values()) {
                if (system.label.equals(row.get("system"))) {
                    loaded.put(system, new LoadedSystem(system, row.get("version"), row.get("graph")));
                }
            }
        }
        return loaded;
    }

    public List<Coding> code(String chunkText, List<FactToCode> facts, Map<CodeSystem, LoadedSystem> loaded) {
        List<Coding> codings = new ArrayList<>();
        List<Item> pending = new ArrayList<>();
        for (FactToCode fact : facts) {
            if (!CODED_STATUSES.contains(fact.status())) {
                continue;
            }
            for (CodeSystem system : SYSTEMS_BY_FACT_TYPE.getOrDefault(fact.type(), List.of())) {
                LoadedSystem loadedSystem = loaded.get(system);
                if (loadedSystem == null) {
                    continue;
                }
                Optional<Candidate> written = writtenCode(chunkText, fact, loadedSystem);
                if (written.isPresent()) {
                    codings.add(new Coding(fact.factUri(), system, loadedSystem.version(), written.get().code(),
                            written.get().display(), "document", "high"));
                    continue;
                }
                Optional<Decision> cached = cache.get(cacheKey(loadedSystem, fact.name()));
                if (cached != null) {
                    cached.ifPresent(decision -> codings.add(new Coding(fact.factUri(), system, loadedSystem.version(),
                            decision.code(), decision.display(), "suggested", decision.confidence())));
                    continue;
                }
                Item item = new Item(fact, loadedSystem);
                item.candidates = search(loadedSystem, List.of(fact.name()), searchWords(fact.name()));
                pending.add(item);
            }
        }
        if (pending.isEmpty()) {
            return codings;
        }

        List<Item> withoutCandidates = pending.stream().filter(item -> item.candidates.isEmpty()).toList();
        if (!withoutCandidates.isEmpty()) {
            searchWithFormalTerms(withoutCandidates);
        }
        List<Item> choosable = pending.stream().filter(item -> !item.candidates.isEmpty()).toList();
        Map<Item, Decision> decisions = choose(choosable);
        for (Item item : pending) {
            Decision decision = decisions.get(item);
            boolean decided = decisions.containsKey(item) || item.candidates.isEmpty();
            if (decided) {
                cache.put(cacheKey(item.system, item.fact.name()), Optional.ofNullable(decision));
            }
            if (decision != null) {
                codings.add(new Coding(item.fact.factUri(), item.system.system(), item.system.version(), decision.code(),
                        decision.display(), "suggested", decision.confidence()));
            }
        }
        return codings;
    }

    /**
     * A code written next to the fact, inside its evidence or right after it, that exists in the code system. The
     * whole sentence is not enough: table text has no sentence breaks, so one row's code would go to every other row.
     */
    Optional<Candidate> writtenCode(String chunkText, FactToCode fact, LoadedSystem system) {
        String sentence = sentenceAround(chunkText, fact.evidence());
        int evidenceStart = sentence.toLowerCase(Locale.ROOT).indexOf(fact.evidence().toLowerCase(Locale.ROOT));
        int latestStart = evidenceStart + fact.evidence().length() + MAX_GAP_BEFORE_WRITTEN_CODE;
        Matcher matcher = WRITTEN_CODES.get(system.system()).matcher(sentence);
        while (matcher.find()) {
            if (evidenceStart < 0 || matcher.start() < evidenceStart || matcher.start() > latestStart) {
                continue;
            }
            String code = matcher.group(1).toUpperCase(Locale.ROOT);
            Optional<Candidate> found = lookup(system, code);
            if (found.isPresent()) {
                return found;
            }
        }
        return Optional.empty();
    }

    static String sentenceAround(String text, String evidence) {
        int at = text.toLowerCase(Locale.ROOT).indexOf(evidence.toLowerCase(Locale.ROOT));
        if (at < 0) {
            return "";
        }
        int start = Math.max(Math.max(text.lastIndexOf(". ", at), text.lastIndexOf("\n", at)) + 1, 0);
        int end = text.indexOf(". ", at + evidence.length());
        return text.substring(start, end < 0 ? text.length() : end + 1).trim();
    }

    private Optional<Candidate> lookup(LoadedSystem system, String code) {
        return allegroGraphClient.select("""
                PREFIX kg: <%s>
                SELECT ?display WHERE { GRAPH <%s> { ?c kg:codeValue %s ; kg:display ?display } } LIMIT 1
                """.formatted(AllegroGraphClient.KG, system.graph(), AllegroGraphClient.literal(code)))
                .rows().stream().findFirst().map(row -> new Candidate(code, row.get("display")));
    }

    /**
     * Searches the code system for each phrase: all words must match first; if that finds too little, each phrase is
     * tried again with one word left out. Results are ranked by how many of the phrase's words they contain and then
     * by shortness, since the shortest matching title is usually the general code.
     */
    List<Candidate> search(LoadedSystem system, List<String> phrases, List<String> rankingWords) {
        Map<String, Candidate> found = new LinkedHashMap<>();
        Map<String, Integer> rank = new LinkedHashMap<>();
        Map<String, String> names = new LinkedHashMap<>();
        for (String phrase : phrases) {
            List<String> words = searchWords(phrase);
            if (words.isEmpty()) {
                continue;
            }
            searchAllWords(system, words, found, rank, names);
            if (found.size() < 3 && words.size() >= 2) {
                for (int skip = 0; skip < Math.min(words.size(), 5); skip++) {
                    List<String> fewer = new ArrayList<>(words);
                    fewer.remove(skip);
                    searchAllWords(system, fewer, found, rank, names);
                }
            }
        }
        List<String> ranking = rankingWords.isEmpty() ? phrases.stream().flatMap(phrase -> searchWords(phrase).stream()).toList() : rankingWords;
        // LOINC titles use "unspecified" for other things ("unspecified duration"), so only ICD titles get the preference.
        boolean preferGeneral = system.system() != CodeSystem.LOINC;
        return found.values().stream()
                .sorted(Comparator.comparingInt((Candidate candidate) -> -matchScore(names.getOrDefault(candidate.code(), candidate.display()), ranking))
                        .thenComparingInt(candidate -> preferGeneral && searchWords(candidate.display()).stream().anyMatch(GENERAL_WORDS::contains) ? 0 : 1)
                        .thenComparingInt(candidate -> rank.getOrDefault(candidate.code(), Integer.MAX_VALUE))
                        .thenComparingInt(candidate -> candidate.display().length()))
                .limit(CANDIDATES)
                .toList();
    }

    /** names receives each code's title plus its short name, which is what ranking compares the fact's words with. */
    private void searchAllWords(LoadedSystem system, List<String> words, Map<String, Candidate> found, Map<String, Integer> rank,
                                Map<String, String> names) {
        String filter = switch (system.system()) {
            case LOINC -> "?c kg:status \"ACTIVE\" . OPTIONAL { ?c kg:commonTestRank ?testRank }";
            default -> "?c kg:billable true .";
        };
        String query = """
                PREFIX kg: <%s>
                PREFIX fti: <http://franz.com/ns/allegrograph/2.2/textindex/>
                SELECT DISTINCT ?value ?display ?short ?testRank WHERE {
                  GRAPH <%s> { ?c fti:match (%s "%s") ; kg:codeValue ?value ; kg:display ?display .
                               OPTIONAL { ?c kg:shortDisplay ?short } %s }
                } LIMIT %d
                """.formatted(AllegroGraphClient.KG, system.graph(), AllegroGraphClient.literal(String.join(" ", words)),
                TerminologyLoader.FREETEXT_INDEX, filter, SEARCH_LIMIT);
        for (Map<String, String> row : allegroGraphClient.select(query).rows()) {
            found.putIfAbsent(row.get("value"), new Candidate(row.get("value"), row.get("display")));
            names.putIfAbsent(row.get("value"), row.get("display") + " " + row.getOrDefault("short", ""));
            String testRank = row.get("testRank");
            if (testRank != null && !testRank.isBlank()) {
                rank.put(row.get("value"), Integer.parseInt(testRank));
            }
        }
    }

    /** Lower-case words of at least two letters or digits, without stop words, safe to put in a free-text query. */
    static List<String> searchWords(String text) {
        List<String> words = new ArrayList<>();
        for (String word : text.toLowerCase(Locale.ROOT).split("[^a-z0-9]+")) {
            if (word.length() >= 2 && !STOP_WORDS.contains(word) && !words.contains(word)) {
                words.add(word);
            }
        }
        return words;
    }

    /**
     * 2 points per word that appears in the title as it is (or inside a longer title word, as "neuropathy" in
     * "polyneuropathy"), 1 point when only its first five letters match ("diabetic" and "diabetes").
     */
    static int matchScore(String title, List<String> words) {
        List<String> titleWords = searchWords(title);
        int score = 0;
        for (String word : words) {
            String stem = word.substring(0, Math.min(word.length(), 5));
            if (titleWords.stream().anyMatch(titleWord -> titleWord.contains(word))) {
                score += 2;
            } else if (titleWords.stream().anyMatch(titleWord -> titleWord.startsWith(stem))) {
                score += 1;
            }
        }
        return score;
    }

    /** One LLM call that turns everyday terms ("appendectomy") into the code system's own vocabulary, then searches again. */
    private void searchWithFormalTerms(List<Item> items) {
        StringBuilder prompt = new StringBuilder();
        for (int i = 0; i < items.size(); i++) {
            Item item = items.get(i);
            prompt.append("Item ").append(i + 1).append(" - ").append(item.system.system().label).append(": ")
                    .append(describe(item.fact)).append('\n');
        }
        ObjectNode entry = objectMapper.createObjectNode().put("type", "object");
        ObjectNode fields = entry.putObject("properties");
        fields.putObject("item").put("type", "integer");
        fields.putObject("terms").put("type", "array").putObject("items").put("type", "string");
        entry.putArray("required").add("item").add("terms");
        JsonNode response = ask(SEARCH_TERMS_PROMPT, prompt.toString(), "items", entry);
        for (JsonNode node : response.path("items")) {
            int index = node.path("item").asInt() - 1;
            if (index < 0 || index >= items.size()) {
                continue;
            }
            List<String> terms = new ArrayList<>();
            node.path("terms").forEach(term -> {
                if (!term.asText().isBlank() && terms.size() < 3) {
                    terms.add(term.asText());
                }
            });
            Item item = items.get(index);
            item.candidates = search(item.system, terms, List.of());
        }
    }

    /** One LLM call that picks a candidate, or none, for every item; codes outside an item's candidates are dropped. */
    private Map<Item, Decision> choose(List<Item> items) {
        Map<Item, Decision> decisions = new LinkedHashMap<>();
        if (items.isEmpty()) {
            return decisions;
        }
        StringBuilder prompt = new StringBuilder();
        Set<String> allCodes = new LinkedHashSet<>();
        for (int i = 0; i < items.size(); i++) {
            Item item = items.get(i);
            prompt.append("Item ").append(i + 1).append(" - ").append(item.system.system().label).append('\n')
                    .append("Fact: ").append(describe(item.fact)).append('\n').append("Candidates:\n");
            for (Candidate candidate : item.candidates) {
                prompt.append("- ").append(candidate.code()).append(": ").append(candidate.display()).append('\n');
                allCodes.add(candidate.code());
            }
            prompt.append('\n');
        }
        allCodes.add(NONE);
        ObjectNode entry = objectMapper.createObjectNode().put("type", "object");
        ObjectNode fields = entry.putObject("properties");
        fields.putObject("item").put("type", "integer");
        ArrayNode codeEnum = fields.putObject("code").put("type", "string").putArray("enum");
        allCodes.forEach(codeEnum::add);
        ArrayNode confidenceEnum = fields.putObject("confidence").put("type", "string").putArray("enum");
        CONFIDENCES.forEach(confidenceEnum::add);
        entry.putArray("required").add("item").add("code").add("confidence");

        JsonNode response = ask(SELECT_PROMPT, prompt.toString(), "codings", entry);
        for (JsonNode node : response.path("codings")) {
            int index = node.path("item").asInt() - 1;
            if (index < 0 || index >= items.size() || decisions.containsKey(items.get(index))) {
                continue;
            }
            Item item = items.get(index);
            String code = node.path("code").asText();
            String confidence = CONFIDENCES.contains(node.path("confidence").asText()) ? node.path("confidence").asText() : "low";
            // No code is safer than a doubtful one: a low-confidence choice is treated like "NONE".
            if (code.equals(NONE) || confidence.equals("low")) {
                decisions.put(item, null);
                continue;
            }
            item.candidates.stream().filter(candidate -> candidate.code().equals(code)).findFirst()
                    .ifPresent(candidate -> decisions.put(item, new Decision(candidate.code(), candidate.display(), confidence)));
        }
        return decisions;
    }

    private JsonNode ask(String system, String prompt, String listName, ObjectNode entrySchema) {
        ObjectNode schema = objectMapper.createObjectNode().put("type", "object");
        schema.putObject("properties").putObject(listName).put("type", "array").set("items", entrySchema);
        schema.putArray("required").add(listName);
        try {
            return objectMapper.readTree(ollamaClient.chat(system, prompt, schema));
        } catch (IOException exception) {
            throw new IllegalStateException("The local model returned invalid JSON for coding", exception);
        }
    }

    private static String describe(FactToCode fact) {
        StringBuilder text = new StringBuilder(fact.type()).append(" \"").append(fact.name()).append('"');
        if (fact.value() != null && !fact.value().isBlank()) {
            text.append(", value ").append(fact.value());
        }
        if (fact.status().equals("past")) {
            text.append(", past");
        }
        return text.append(" (evidence: \"").append(fact.evidence()).append("\")").toString();
    }

    private static String cacheKey(LoadedSystem system, String name) {
        return system.system().key + "|" + system.version() + "|" + String.join(" ", searchWords(name));
    }
}
