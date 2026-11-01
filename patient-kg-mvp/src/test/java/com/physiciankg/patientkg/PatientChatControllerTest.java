package com.physiciankg.patientkg;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class PatientChatControllerTest {
    @Test
    void ordersRowsAboutTheSameThingOldestDocumentFirst() {
        AllegroGraphClient.QueryResult result = new AllegroGraphClient.QueryResult(List.of("name", "fileName", "chunkNumber"), List.of(
                Map.of("name", "Metformin", "fileName", "new.pdf", "chunkNumber", "1"),
                Map.of("name", "lisinopril", "fileName", "new.pdf", "chunkNumber", "10"),
                Map.of("name", "Lisinopril", "fileName", "new.pdf", "chunkNumber", "2"),
                Map.of("name", "Lisinopril", "fileName", "old.pdf", "chunkNumber", "3"),
                Map.of("name", "Lisinopril", "fileName", "undated.pdf", "chunkNumber", "1")));

        AllegroGraphClient.QueryResult ordered = PatientChatController.inTimeOrder(result,
                Map.of("new.pdf", "2026-10-30", "old.pdf", "2026-04-14"));

        assertThat(ordered.rows()).extracting(row -> row.get("fileName") + "#" + row.get("chunkNumber"))
                .containsExactly("undated.pdf#1", "old.pdf#3", "new.pdf#2", "new.pdf#10", "new.pdf#1");
        assertThat(ordered.rows().get(1)).containsEntry("documentDate", "2026-04-14");
        assertThat(ordered.rows().get(0)).doesNotContainKey("documentDate");
        assertThat(ordered.variables()).contains("documentDate");
    }

    @Test
    void leavesResultsWithoutAFileNameUnchanged() {
        AllegroGraphClient.QueryResult counts = new AllegroGraphClient.QueryResult(List.of("documentCount"), List.of(Map.of("documentCount", "5")));

        assertThat(PatientChatController.inTimeOrder(counts, Map.of("new.pdf", "2026-10-30"))).isSameAs(counts);
    }
}
