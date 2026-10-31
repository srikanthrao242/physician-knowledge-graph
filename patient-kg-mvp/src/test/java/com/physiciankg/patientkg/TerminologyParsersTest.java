package com.physiciankg.patientkg;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TerminologyParsersTest {
    @TempDir
    Path folder;

    private static String orderLine(int order, String code, int valid, String shortTitle, String longTitle) {
        return String.format("%05d %-7s %d %-60s %s", order, code, valid, shortTitle, longTitle);
    }

    @Test
    void parsesIcd10CmOrderFileWithDotsAndParents() throws IOException {
        Path file = write("icd10cm-order-2027.txt",
                orderLine(4300, "E11", 0, "Type 2 diabetes mellitus", "Type 2 diabetes mellitus"),
                orderLine(4314, "E112", 0, "Type 2 diabetes mellitus with kidney complications", "Type 2 diabetes mellitus with kidney complications"),
                orderLine(4315, "E1122", 1, "Type 2 diabetes mellitus w diabetic chronic kidney disease",
                        "Type 2 diabetes mellitus with diabetic chronic kidney disease"));

        List<TerminologyParsers.TerminologyCode> codes = TerminologyParsers.parseIcd10Order(file, true);

        assertThat(codes).extracting(TerminologyParsers.TerminologyCode::code).containsExactly("E11", "E11.2", "E11.22");
        TerminologyParsers.TerminologyCode leaf = codes.get(2);
        assertThat(leaf.display()).isEqualTo("Type 2 diabetes mellitus with diabetic chronic kidney disease");
        assertThat(leaf.shortDisplay()).isEqualTo("Type 2 diabetes mellitus w diabetic chronic kidney disease");
        assertThat(leaf.billable()).isTrue();
        assertThat(leaf.parent()).isEqualTo("E11.2");
        assertThat(codes.get(0).billable()).isFalse();
        assertThat(codes.get(0).parent()).isNull();
    }

    @Test
    void parsesIcd10PcsWithoutDots() throws IOException {
        Path file = write("icd10pcs_order_2027.txt",
                orderLine(32800, "0DT", 0, "Gastrointestinal System, Resection", "Gastrointestinal System, Resection"),
                orderLine(32848, "0DTJ4ZZ", 1, "Resection of Appendix, Perc Endo Approach", "Resection of Appendix, Percutaneous Endoscopic Approach"));

        List<TerminologyParsers.TerminologyCode> codes = TerminologyParsers.parseIcd10Order(file, false);

        assertThat(codes.get(1).code()).isEqualTo("0DTJ4ZZ");
        assertThat(codes.get(1).parent()).isEqualTo("0DT");
        assertThat(codes.get(1).display()).isEqualTo("Resection of Appendix, Percutaneous Endoscopic Approach");
    }

    /** Builds a fixed-width HCPCS line from 1-based start positions. */
    private static String hcpcsLine(String code, String sequence, String recordId, String longText, String shortText,
                                    String added, String termination) {
        char[] line = " ".repeat(320).toCharArray();
        put(line, 1, code);
        put(line, 6, sequence);
        put(line, 11, recordId);
        put(line, 12, longText);
        put(line, 92, shortText);
        put(line, 269, added);
        put(line, 285, termination);
        return new String(line).stripTrailing();
    }

    private static void put(char[] line, int begin, String value) {
        value.getChars(0, value.length(), line, begin - 1);
    }

    @Test
    void parsesHcpcsJoiningContinuationLinesAndSkippingModifiersAndTerminatedCodes() throws IOException {
        Path file = write("HCPC2026_OCT_ANWEB_v2.txt",
                hcpcsLine("A0080", "00100", "3", "Non-emergency transportation, per mile - vehicle provided by volunteer", "Noner transport per mile", "20010101", ""),
                hcpcsLine("A0080", "00200", "4", "(individual or organization), with no vested interest", "", "", ""),
                hcpcsLine("   A1", "00100", "7", "Dressing for one wound", "", "", ""),
                hcpcsLine("G0008", "00100", "3", "Administration of influenza virus vaccine", "Admin influenza virus vac", "19930101", ""),
                hcpcsLine("G9999", "00100", "3", "Old code", "Old code", "20100101", "20201231"));

        List<TerminologyParsers.TerminologyCode> codes = TerminologyParsers.parseHcpcs(file, LocalDate.of(2026, 10, 28));

        assertThat(codes).extracting(TerminologyParsers.TerminologyCode::code).containsExactly("A0080", "G0008");
        assertThat(codes.get(0).display()).isEqualTo("Non-emergency transportation, per mile - vehicle provided by volunteer "
                + "(individual or organization), with no vested interest");
        assertThat(codes.get(1).shortDisplay()).isEqualTo("Admin influenza virus vac");
        assertThat(codes.get(1).attributes()).containsEntry("addedDate", "1993-01-01");
    }

    @Test
    void parsesIcd11TabulationWithQuotedFieldsParentsAndExtensions() throws IOException {
        String header = String.join("\t", "Foundation URI", "Linearization URI", "Code", "BlockId", "Title", "ClassKind",
                "DepthInKind", "IsResidual", "ChapterNo", "BrowserLink", "isLeaf", "Primary tabulation", "Grouping1",
                "Grouping2", "Grouping3", "Grouping4", "Grouping5", "CodingNote", "Parent", "Version:2026 Jan 17 - 05:30 UTC");
        Path file = write("SimpleTabulation-ICD-11-MMS-en.txt", "﻿" + header,
                row("http://id.who.int/icd/entity/761947693", "BA00", "- - Essential hypertension", "False", "11", "", ""),
                row("", "BA00.Z", "- - - Essential hypertension, unspecified", "True", "11", "", "http://id.who.int/icd/entity/761947693"),
                row("http://id.who.int/icd/entity/119724091", "5A11", "- - - Type 2 diabetes mellitus", "True", "05",
                        "Use additional code, if \"\"desired\"\", for complications", ""),
                row("http://id.who.int/icd/entity/1", "XA1234", "- Left", "True", "X", "", ""));

        List<TerminologyParsers.TerminologyCode> codes = TerminologyParsers.parseIcd11(file);

        assertThat(codes).extracting(TerminologyParsers.TerminologyCode::code).containsExactly("BA00", "BA00.Z", "5A11", "XA1234");
        assertThat(codes.get(1).display()).isEqualTo("Essential hypertension, unspecified");
        assertThat(codes.get(1).parent()).isEqualTo("BA00");
        assertThat(codes.get(1).billable()).isTrue();
        assertThat(codes.get(0).billable()).isFalse();
        assertThat(codes.get(2).sameAs()).isEqualTo("http://id.who.int/icd/entity/119724091");
        assertThat(codes.get(2).attributes()).containsEntry("codingNote", "Use additional code, if \"desired\", for complications");
        assertThat(codes.get(3).billable()).isFalse();
        assertThat(codes.get(3).attributes()).containsEntry("isExtension", "true");
        assertThat(TerminologyParsers.locate(CodeSystem.ICD11, folder).version()).isEqualTo("2026-01");
    }

    private static String row(String foundationUri, String code, String title, String leaf, String chapter, String codingNote, String parent) {
        return String.join("\t", quote(foundationUri), quote(""), quote(code), quote(""), quote(title), quote("category"),
                quote("1"), quote("False"), quote(chapter), quote(""), quote(leaf), quote("True"), quote(""), quote(""),
                quote(""), quote(""), quote(""), quote(codingNote), quote(parent));
    }

    private static String quote(String value) {
        return "\"" + value + "\"";
    }

    @Test
    void parsesLoincKeepingActiveLabAndClinicalCodes() throws IOException {
        String header = "\"LOINC_NUM\",\"COMPONENT\",\"PROPERTY\",\"TIME_ASPCT\",\"SYSTEM\",\"SCALE_TYP\",\"METHOD_TYP\",\"CLASS\","
                + "\"DefinitionDescription\",\"STATUS\",\"CONSUMER_NAME\",\"CLASSTYPE\",\"SHORTNAME\",\"EXAMPLE_UCUM_UNITS\","
                + "\"LONG_COMMON_NAME\",\"COMMON_TEST_RANK\",\"DisplayName\"";
        Path file = write("Loinc.csv", header,
                "\"4548-4\",\"Hemoglobin A1c/Hemoglobin.total\",\"MFr\",\"Pt\",\"Bld\",\"Qn\",\"\",\"CHEM\","
                        + "\"Line one,\nline two\",\"ACTIVE\",\"Hemoglobin A1c\",\"1\",\"Hgb A1c MFr Bld\",\"%\","
                        + "\"Hemoglobin A1c/Hemoglobin.total in Blood\",\"105\",\"Hemoglobin A1c/Hemoglobin.total [Mass Fraction] in Blood\"",
                "\"13457-7\",\"Cholesterol.in LDL\",\"MCnc\",\"Pt\",\"Ser/Plas\",\"Qn\",\"Calculated\",\"CHEM\",\"\",\"ACTIVE\",\"\",\"1\","
                        + "\"LDLc SerPl Calc-mCnc\",\"mg/dL\",\"Cholesterol in LDL [Mass/volume] in Serum or Plasma by calculation\",\"0\",\"\"",
                "\"1-8\",\"Old\",\"\",\"\",\"\",\"\",\"\",\"\",\"\",\"DEPRECATED\",\"\",\"1\",\"\",\"\",\"Old test\",\"0\",\"\"",
                "\"2-6\",\"Survey\",\"\",\"\",\"\",\"\",\"\",\"\",\"\",\"ACTIVE\",\"\",\"4\",\"\",\"\",\"Survey question\",\"0\",\"\"");

        List<TerminologyParsers.TerminologyCode> codes = TerminologyParsers.parseLoinc(file);

        assertThat(codes).extracting(TerminologyParsers.TerminologyCode::code).containsExactly("4548-4", "13457-7");
        TerminologyParsers.TerminologyCode hba1c = codes.get(0);
        assertThat(hba1c.display()).isEqualTo("Hemoglobin A1c/Hemoglobin.total in Blood");
        assertThat(hba1c.shortDisplay()).isEqualTo("Hgb A1c MFr Bld");
        assertThat(hba1c.synonyms()).containsExactly("Hemoglobin A1c", "Hemoglobin A1c/Hemoglobin.total [Mass Fraction] in Blood");
        assertThat(hba1c.attributes()).containsEntry("specimen", "Bld").containsEntry("classType", "Laboratory")
                .containsEntry("commonTestRank", "105").doesNotContainKey("method");
        assertThat(codes.get(1).attributes()).containsEntry("method", "Calculated").doesNotContainKey("commonTestRank");
    }

    @Test
    void writesEachCodeAsNQuadsInTheVersionGraph() {
        StringBuilder out = new StringBuilder();
        TerminologyParsers.TerminologyCode code = new TerminologyParsers.TerminologyCode("E11.22",
                "Type 2 diabetes mellitus with \"diabetic\" chronic kidney disease", "T2DM w CKD", true, "E11.2", null,
                List.of("Diabetic kidney disease"), Map.of());
        String graph = TerminologyLoader.graphUri(CodeSystem.ICD10CM, "FY2027");

        int statements = TerminologyLoader.appendCode(out, CodeSystem.ICD10CM, graph, code);

        assertThat(graph).isEqualTo("https://example.org/graph/terminology/icd10cm/FY2027");
        assertThat(out.toString().lines()).hasSize(statements).allSatisfy(line ->
                assertThat(line).startsWith("<https://example.org/code/icd10cm/E11.22> ").endsWith(" <" + graph + "> ."));
        assertThat(out.toString())
                .contains("<https://example.org/kg/display> \"Type 2 diabetes mellitus with \\\"diabetic\\\" chronic kidney disease\"")
                .contains("<https://example.org/kg/billable> \"true\"^^<http://www.w3.org/2001/XMLSchema#boolean>")
                .contains("<https://example.org/kg/parent> <https://example.org/code/icd10cm/E11.2>")
                .contains("<https://example.org/kg/synonym> \"Diabetic kidney disease\"");
    }

    private Path write(String name, String... lines) throws IOException {
        Path dir = folder.resolve("icd11");
        Files.createDirectories(dir);
        Path file = dir.resolve(name);
        Files.writeString(file, String.join("\r\n", lines) + "\r\n", StandardCharsets.UTF_8);
        return file;
    }
}
