package com.physiciankg.patientkg;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** root: the folder scripts/download-terminology.sh fills with code-system releases. */
@ConfigurationProperties(prefix = "terminology")
public record TerminologyProperties(String root) {
}
