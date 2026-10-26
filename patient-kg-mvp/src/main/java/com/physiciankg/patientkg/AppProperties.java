package com.physiciankg.patientkg;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "app")
public record AppProperties(
        String storageRoot,
        int chunkSize,
        Allegrograph allegrograph
) {
    public record Allegrograph(String sparqlEndpoint, String username, String password, String graphUri) {
    }
}
