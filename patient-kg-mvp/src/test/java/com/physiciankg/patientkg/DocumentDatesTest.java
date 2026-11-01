package com.physiciankg.patientkg;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;

class DocumentDatesTest {
    @Test
    void readsTheLabelledDateAndNotTheDateOfBirth() {
        assertThat(DocumentDates.find(List.of("MRN: 482915 Date of birth: 1968-04-12 (age 58) Sex: Male Visit date: 2026-10-20 Physician: Dr. Hart")))
                .contains(LocalDate.of(2026, 10, 20));
        assertThat(DocumentDates.find(List.of("Patient ID: 482915 Date of birth: 1968-04-12", "Collected: 2026-10-28 08:15 Reported: 2026-10-29 15:40")))
                .contains(LocalDate.of(2026, 10, 28));
    }

    @Test
    void readsMonthNames() {
        assertThat(DocumentDates.find(List.of("Date of service: October 30, 2026"))).contains(LocalDate.of(2026, 10, 30));
        assertThat(DocumentDates.find(List.of("Study date: 3 Mar 2026"))).contains(LocalDate.of(2026, 3, 3));
    }

    @Test
    void fallsBackToTheSignatureDate() {
        assertThat(DocumentDates.find(List.of("HbA1c 8.4%. Electronically signed by Dr. Amelia Hart, MD on 2026-10-20.")))
                .contains(LocalDate.of(2026, 10, 20));
    }

    @Test
    void leavesAmbiguousImpossibleOrUnlabelledDatesOut() {
        assertThat(DocumentDates.find(List.of("Visit date: 03/04/2026"))).isEmpty();
        assertThat(DocumentDates.find(List.of("Visit date: 2026-02-31"))).isEmpty();
        assertThat(DocumentDates.find(List.of("Laboratory Results (drawn 2026-10-15) Date of birth: 1968-04-12"))).isEmpty();
    }
}
