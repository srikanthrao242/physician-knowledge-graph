package com.physiciankg.patientkg;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.Month;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** Finds and parses the code-system release files that scripts/download-terminology.sh places in the terminology folder. */
final class TerminologyParsers {
    private static final Pattern ICD10CM_FILE = Pattern.compile("icd10cm-order-(\\d{4})\\.txt");
    private static final Pattern ICD10PCS_FILE = Pattern.compile("icd10pcs_order_(\\d{4})\\.txt");
    private static final Pattern HCPCS_FILE = Pattern.compile("HCPC(\\d{4})_([A-Z]{3})_ANWEB.*\\.txt");
    private static final Pattern ICD11_FILE = Pattern.compile("SimpleTabulation-ICD-11-MMS-en\\.txt");
    private static final Pattern ICD11_VERSION = Pattern.compile("Version:(\\d{4}) ([A-Za-z]{3})");
    private static final Pattern LOINC_ZIP = Pattern.compile("Loinc_(\\d+\\.\\d+)\\.zip");
    private static final Set<String> LOINC_STATUSES = Set.of("ACTIVE", "TRIAL");
    /** LOINC CLASSTYPE 1 = laboratory, 2 = clinical; surveys (4) and claims attachments (3) are not loaded. */
    private static final Map<String, String> LOINC_CLASS_TYPES = Map.of("1", "Laboratory", "2", "Clinical");

    private TerminologyParsers() {
    }

    record Source(Path file, String version) {
    }

    record TerminologyCode(String code, String display, String shortDisplay, Boolean billable, String parent,
                           String sameAs, List<String> synonyms, Map<String, String> attributes) {
    }

    static Source locate(CodeSystem system, Path root) throws IOException {
        Path folder = root.resolve(system.key);
        return switch (system) {
            case ICD10CM -> latest(folder, ICD10CM_FILE, matcher -> "FY" + matcher.group(1));
            case ICD10PCS -> latest(folder, ICD10PCS_FILE, matcher -> "FY" + matcher.group(1));
            case HCPCS -> latest(folder, HCPCS_FILE, matcher -> matcher.group(1) + "-" + monthNumber(matcher.group(2)));
            case ICD11 -> {
                Path file = latest(folder, ICD11_FILE, matcher -> "").file();
                yield new Source(file, icd11Version(file));
            }
            case LOINC -> {
                Source zip = latest(folder, LOINC_ZIP, matcher -> matcher.group(1));
                Path table = folder.resolve("LoincTable/Loinc.csv");
                if (!Files.isRegularFile(table)) {
                    throw new IllegalStateException("LOINC table not extracted: run scripts/download-terminology.sh to unpack " + zip.file());
                }
                yield new Source(table, zip.version());
            }
        };
    }

    static List<TerminologyCode> parse(CodeSystem system, Path file) throws IOException {
        return switch (system) {
            case ICD10CM -> parseIcd10Order(file, true);
            case ICD10PCS -> parseIcd10Order(file, false);
            case HCPCS -> parseHcpcs(file, LocalDate.now());
            case ICD11 -> parseIcd11(file);
            case LOINC -> parseLoinc(file);
        };
    }

    /**
     * CMS order file, fixed width: order number 1-5, code 7-13, valid flag 15 ("1" = codeable, "0" = header),
     * short title 17-76, long title from 78. ICD-10-CM codes are written without the dot after the third character.
     */
    static List<TerminologyCode> parseIcd10Order(Path file, boolean dotted) throws IOException {
        List<String[]> rows = new ArrayList<>();
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            for (String line; (line = reader.readLine()) != null; ) {
                String code = field(line, 7, 13);
                if (!code.isEmpty()) {
                    String shortTitle = field(line, 17, 76);
                    String longTitle = line.length() > 77 ? line.substring(77).trim() : shortTitle;
                    rows.add(new String[] {code, field(line, 15, 15), shortTitle, longTitle});
                }
            }
        }
        Set<String> codes = new LinkedHashSet<>();
        rows.forEach(row -> codes.add(row[0]));
        List<TerminologyCode> result = new ArrayList<>();
        for (String[] row : rows) {
            String parent = null;
            for (int length = row[0].length() - 1; length >= 3 && parent == null; length--) {
                if (codes.contains(row[0].substring(0, length))) {
                    parent = row[0].substring(0, length);
                }
            }
            result.add(new TerminologyCode(dotted ? withDot(row[0]) : row[0], row[3], row[2], row[1].equals("1"),
                    parent == null ? null : dotted ? withDot(parent) : parent, null, List.of(), Map.of()));
        }
        return result;
    }

    /**
     * CMS HCPCS alpha-numeric file, fixed width per HCPC*_recordlayout.txt: code 1-5, record id 11 (3 = first line of
     * a procedure, 4 = continuation of its long description, 7 and 8 = modifiers), long description 12-91, short
     * description 92-119, date added 269-276, termination date 285-292. Codes terminated on or before asOf are skipped.
     */
    static List<TerminologyCode> parseHcpcs(Path file, LocalDate asOf) throws IOException {
        List<TerminologyCode> result = new ArrayList<>();
        String code = null;
        StringBuilder longDescription = new StringBuilder();
        String shortDescription = "";
        String added = "";
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.ISO_8859_1)) {
            for (String line; (line = reader.readLine()) != null; ) {
                String recordId = field(line, 11, 11);
                if (recordId.equals("4") && code != null && field(line, 1, 5).equals(code)) {
                    longDescription.append(' ').append(field(line, 12, 91));
                    continue;
                }
                if (code != null) {
                    result.add(hcpcsCode(code, longDescription, shortDescription, added));
                    code = null;
                }
                String termination = field(line, 285, 292);
                boolean terminated = !termination.isEmpty()
                        && !LocalDate.parse(termination, DateTimeFormatter.BASIC_ISO_DATE).isAfter(asOf);
                if (recordId.equals("3") && !field(line, 1, 5).isEmpty() && !terminated) {
                    code = field(line, 1, 5);
                    longDescription.setLength(0);
                    longDescription.append(field(line, 12, 91));
                    shortDescription = field(line, 92, 119);
                    added = field(line, 269, 276);
                }
            }
        }
        if (code != null) {
            result.add(hcpcsCode(code, longDescription, shortDescription, added));
        }
        return result;
    }

    private static TerminologyCode hcpcsCode(String code, StringBuilder longDescription, String shortDescription, String added) {
        Map<String, String> attributes = added.isEmpty() ? Map.of()
                : Map.of("addedDate", LocalDate.parse(added, DateTimeFormatter.BASIC_ISO_DATE).toString());
        return new TerminologyCode(code, longDescription.toString().replaceAll("\\s+", " ").trim(), shortDescription,
                true, null, null, List.of(), attributes);
    }

    /**
     * WHO simple tabulation, tab separated with a header row. Only rows with a code are kept; titles carry one "- "
     * per depth level. Parent points to the parent's foundation URI, which is mapped back to the parent's code.
     * Chapter X holds extension codes, which only add detail to a stem code and are never assigned alone.
     */
    static List<TerminologyCode> parseIcd11(Path file) throws IOException {
        List<Map<String, String>> rows = readDelimited(file, '\t');
        Map<String, String> codeByFoundationUri = new HashMap<>();
        for (Map<String, String> row : rows) {
            if (!row.get("Code").isEmpty() && !row.get("Foundation URI").isEmpty()) {
                codeByFoundationUri.put(row.get("Foundation URI"), row.get("Code"));
            }
        }
        List<TerminologyCode> result = new ArrayList<>();
        for (Map<String, String> row : rows) {
            String code = row.get("Code");
            if (code.isEmpty() || !row.get("ClassKind").equals("category")) {
                continue;
            }
            boolean extension = code.startsWith("X");
            Map<String, String> attributes = new LinkedHashMap<>();
            attributes.put("chapter", row.get("ChapterNo"));
            attributes.put("isLeaf", row.get("isLeaf").toLowerCase());
            if (extension) {
                attributes.put("isExtension", "true");
            }
            if (!row.get("CodingNote").isEmpty()) {
                attributes.put("codingNote", row.get("CodingNote"));
            }
            result.add(new TerminologyCode(code, row.get("Title").replaceFirst("^(-\\s*)+", "").trim(), null,
                    row.get("isLeaf").equals("True") && !extension, codeByFoundationUri.get(row.get("Parent")),
                    row.get("Foundation URI").isEmpty() ? null : row.get("Foundation URI"), List.of(), attributes));
        }
        return result;
    }

    /** LOINC table CSV: active and trial laboratory and clinical codes, with the short and consumer names as synonyms. */
    static List<TerminologyCode> parseLoinc(Path file) throws IOException {
        List<TerminologyCode> result = new ArrayList<>();
        for (Map<String, String> row : readDelimited(file, ',')) {
            String classType = LOINC_CLASS_TYPES.get(row.get("CLASSTYPE"));
            if (classType == null || !LOINC_STATUSES.contains(row.get("STATUS"))) {
                continue;
            }
            String display = row.get("LONG_COMMON_NAME");
            Set<String> synonyms = new LinkedHashSet<>();
            for (String name : List.of(row.get("CONSUMER_NAME"), row.get("DisplayName"))) {
                if (!name.isBlank() && !name.equalsIgnoreCase(display)) {
                    synonyms.add(name.trim());
                }
            }
            Map<String, String> attributes = new LinkedHashMap<>();
            putIfPresent(attributes, "component", row.get("COMPONENT"));
            putIfPresent(attributes, "property", row.get("PROPERTY"));
            putIfPresent(attributes, "timeAspect", row.get("TIME_ASPCT"));
            putIfPresent(attributes, "specimen", row.get("SYSTEM"));
            putIfPresent(attributes, "scale", row.get("SCALE_TYP"));
            putIfPresent(attributes, "method", row.get("METHOD_TYP"));
            putIfPresent(attributes, "loincClass", row.get("CLASS"));
            attributes.put("classType", classType);
            attributes.put("status", row.get("STATUS"));
            putIfPresent(attributes, "exampleUnits", row.get("EXAMPLE_UCUM_UNITS"));
            if (!row.get("COMMON_TEST_RANK").isEmpty() && !row.get("COMMON_TEST_RANK").equals("0")) {
                attributes.put("commonTestRank", row.get("COMMON_TEST_RANK"));
            }
            result.add(new TerminologyCode(row.get("LOINC_NUM"), display, row.get("SHORTNAME"), null, null, null,
                    List.copyOf(synonyms), attributes));
        }
        return result;
    }

    /** Reads a header row and records, with RFC 4180 quoting: quoted fields may hold the delimiter, "" and newlines. */
    static List<Map<String, String>> readDelimited(Path file, char delimiter) throws IOException {
        List<Map<String, String>> rows = new ArrayList<>();
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            List<String> header = readRecord(reader, delimiter);
            if (header == null) {
                return rows;
            }
            header.set(0, header.get(0).replace("﻿", ""));
            for (List<String> record; (record = readRecord(reader, delimiter)) != null; ) {
                if (record.size() == 1 && record.get(0).isEmpty()) {
                    continue;
                }
                Map<String, String> row = new HashMap<>();
                for (int i = 0; i < header.size(); i++) {
                    row.put(header.get(i), i < record.size() ? record.get(i).trim() : "");
                }
                rows.add(row);
            }
        }
        return rows;
    }

    static List<String> readRecord(Reader reader, char delimiter) throws IOException {
        List<String> fields = new ArrayList<>();
        StringBuilder field = new StringBuilder();
        boolean quoted = false;
        boolean read = false;
        for (int c; (c = reader.read()) != -1; ) {
            read = true;
            if (quoted) {
                if (c == '"') {
                    reader.mark(1);
                    int next = reader.read();
                    if (next == '"') {
                        field.append('"');
                    } else {
                        quoted = false;
                        if (next != -1) {
                            reader.reset();
                        }
                    }
                } else {
                    field.append((char) c);
                }
            } else if (c == '"') {
                quoted = true;
            } else if (c == delimiter) {
                fields.add(field.toString());
                field.setLength(0);
            } else if (c == '\n') {
                fields.add(field.toString());
                return fields;
            } else if (c != '\r') {
                field.append((char) c);
            }
        }
        if (!read) {
            return null;
        }
        fields.add(field.toString());
        return fields;
    }

    private static Source latest(Path folder, Pattern fileName, Function<Matcher, String> version) throws IOException {
        if (!Files.isDirectory(folder)) {
            throw new IllegalStateException("Missing folder " + folder + ": run scripts/download-terminology.sh first");
        }
        try (Stream<Path> files = Files.walk(folder, 3)) {
            return files.map(path -> {
                        Matcher matcher = fileName.matcher(path.getFileName().toString());
                        return matcher.matches() ? new Source(path, version.apply(matcher)) : null;
                    })
                    .filter(Objects::nonNull)
                    .max(Comparator.comparing(Source::version))
                    .orElseThrow(() -> new IllegalStateException("No file matching " + fileName.pattern() + " in " + folder));
        }
    }

    private static String icd11Version(Path file) throws IOException {
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            Matcher matcher = ICD11_VERSION.matcher(String.valueOf(reader.readLine()));
            if (!matcher.find()) {
                throw new IllegalStateException("No release version in the header of " + file);
            }
            return matcher.group(1) + "-" + monthNumber(matcher.group(2));
        }
    }

    private static String monthNumber(String abbreviation) {
        return Arrays.stream(Month.values())
                .filter(month -> month.name().startsWith(abbreviation.toUpperCase()))
                .findFirst()
                .map(month -> String.format("%02d", month.getValue()))
                .orElseThrow(() -> new IllegalStateException("Unknown month " + abbreviation));
    }

    private static String withDot(String code) {
        return code.length() > 3 ? code.substring(0, 3) + "." + code.substring(3) : code;
    }

    /** Characters begin to end, 1-based and inclusive as in the CMS record layouts; short lines give "". */
    private static String field(String line, int begin, int end) {
        return line.length() < begin ? "" : line.substring(begin - 1, Math.min(end, line.length())).trim();
    }

    private static void putIfPresent(Map<String, String> attributes, String name, String value) {
        if (value != null && !value.isBlank()) {
            attributes.put(name, value.trim());
        }
    }
}
