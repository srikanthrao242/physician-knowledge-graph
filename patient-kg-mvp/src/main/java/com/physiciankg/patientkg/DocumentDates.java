package com.physiciankg.patientkg;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Finds the date of a clinical document from its labelled header, e.g. "Visit date: 2026-10-20", so answers can tell
 * which of a patient's documents is newest. Falls back to the signature date. Dates of birth and dates inside the
 * clinical text are never used. Numeric dates such as 03/04/2026 are ignored because day and month order is ambiguous:
 * a document without a date is safer than a document with the wrong one.
 */
final class DocumentDates {
    private static final String DATE = "(\\d{4}-\\d{2}-\\d{2}|\\d{1,2}\\s+[A-Za-z]{3,9}\\.?,?\\s+\\d{4}|[A-Za-z]{3,9}\\.?\\s+\\d{1,2},?\\s+\\d{4})";
    private static final Pattern LABELLED = Pattern.compile("(?i)\\b(?:visit date|date of visit|date of service|service date|encounter date"
            + "|consultation date|consult date|study date|exam date|examination date|collection date|collected|report date|reported|note date)"
            + "\\s*[:#-]?\\s*" + DATE);
    private static final Pattern SIGNED = Pattern.compile("(?i)\\bsigned\\b.{0,80}?\\bon\\s+" + DATE);
    private static final List<DateTimeFormatter> FORMATS = List.of("uuuu-MM-dd", "d MMM uuuu", "d MMMM uuuu", "MMM d uuuu", "MMMM d uuuu").stream()
            .map(pattern -> new DateTimeFormatterBuilder().parseCaseInsensitive().appendPattern(pattern).toFormatter(Locale.ENGLISH)
                    .withResolverStyle(ResolverStyle.STRICT))
            .toList();

    private DocumentDates() {
    }

    static Optional<LocalDate> find(List<String> chunks) {
        String text = String.join(" ", chunks);
        return first(LABELLED, text).or(() -> first(SIGNED, text));
    }

    private static Optional<LocalDate> first(Pattern pattern, String text) {
        Matcher matcher = pattern.matcher(text);
        while (matcher.find()) {
            Optional<LocalDate> date = parse(matcher.group(1));
            if (date.isPresent()) {
                return date;
            }
        }
        return Optional.empty();
    }

    private static Optional<LocalDate> parse(String text) {
        String normalized = text.replaceAll("[.,]", "").replaceAll("\\s+", " ");
        for (DateTimeFormatter format : FORMATS) {
            try {
                return Optional.of(LocalDate.parse(normalized, format));
            } catch (DateTimeParseException ignored) {
                // Try the next format.
            }
        }
        return Optional.empty();
    }
}
