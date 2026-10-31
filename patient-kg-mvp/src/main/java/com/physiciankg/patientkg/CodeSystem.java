package com.physiciankg.patientkg;

import java.util.Arrays;
import java.util.List;

/**
 * Code systems the terminology loader reads from the terminology folder. Each version is stored in its own named
 * graph; systemUri is the code system's standard FHIR identifier.
 */
enum CodeSystem {
    ICD10CM("ICD-10-CM", "icd10cm", "http://hl7.org/fhir/sid/icd-10-cm", List.of("E11.22", "E11.42", "I10", "N18.31")),
    ICD10PCS("ICD-10-PCS", "icd10pcs", "http://www.cms.gov/Medicare/Coding/ICD10", List.of("0DTJ4ZZ")),
    HCPCS("HCPCS", "hcpcs", "http://www.cms.gov/Medicare/Coding/HCPCSReleaseCodeSets", List.of("G0008")),
    ICD11("ICD-11", "icd11", "http://id.who.int/icd/release/11/mms", List.of("5A11", "BA00.Z", "GB61.1")),
    LOINC("LOINC", "loinc", "http://loinc.org", List.of("4548-4", "2160-0", "8480-6"));

    final String label;
    final String key;
    final String systemUri;
    /** Codes that must exist after a load, so a wrongly parsed file fails loudly instead of loading quietly. */
    final List<String> spotChecks;

    CodeSystem(String label, String key, String systemUri, List<String> spotChecks) {
        this.label = label;
        this.key = key;
        this.systemUri = systemUri;
        this.spotChecks = spotChecks;
    }

    static CodeSystem fromKey(String key) {
        return Arrays.stream(values())
                .filter(system -> system.key.equalsIgnoreCase(key.trim()))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unknown code system '" + key + "'. Use all or "
                        + String.join(", ", Arrays.stream(values()).map(system -> system.key).toList())));
    }
}
