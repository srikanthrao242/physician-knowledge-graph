package com.physiciankg.patientkg;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;

class TextExtractionServiceTest {
    private static TextExtractionService service(int chunkSize) {
        return new TextExtractionService(new AppProperties("./uploads", chunkSize, null, null));
    }

    @Test
    void keepsSentencesWholeAndWithinChunkSize() {
        String text = "MRN 12345. BP 160/100 mmHg. HbA1c 7.5%. Known diabetes. Continue metformin 500 mg twice daily. Review after 2 weeks.";

        List<String> chunks = service(40).chunk(text);

        assertThat(chunks).allSatisfy(chunk -> assertThat(chunk.length()).isLessThanOrEqualTo(40));
        assertThat(String.join(" ", chunks)).isEqualTo(text);
        assertThat(chunks).anySatisfy(chunk -> assertThat(chunk).contains("BP 160/100 mmHg."));
        assertThat(chunks).anySatisfy(chunk -> assertThat(chunk).contains("HbA1c 7.5%."));
    }

    @Test
    void doesNotSplitAfterTitles() {
        List<String> chunks = service(30).chunk("Seen today. Physician: Dr. K. Meera Rao. Plan reviewed.");

        assertThat(chunks).anySatisfy(chunk -> assertThat(chunk).contains("Dr. K. Meera Rao."));
    }

    @Test
    void splitsAnOverlongSentenceAtWordBoundaries() {
        String text = "Patient reports intermittent chest discomfort on exertion relieved by rest over several weeks";

        List<String> chunks = service(30).chunk(text);

        assertThat(chunks).allSatisfy(chunk -> assertThat(chunk.length()).isLessThanOrEqualTo(30));
        assertThat(String.join(" ", chunks)).isEqualTo(text);
    }
}
