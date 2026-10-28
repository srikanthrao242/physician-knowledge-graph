package com.physiciankg.patientkg;

final class PatientIds {
    private PatientIds() {
    }

    static void requireSafe(String patientId) {
        if (!patientId.matches("[A-Za-z0-9_-]{1,64}")) {
            throw new IllegalArgumentException("Patient ID must contain only letters, numbers, underscores, or hyphens");
        }
    }
}
