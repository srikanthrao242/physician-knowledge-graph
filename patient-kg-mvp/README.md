# Patient KG MVP

This is the smallest backend vertical slice for the project:

```text
Selected patient ID → PDF/image upload → Apache Tika text extraction
→ store document/chunks in AllegroGraph → patient-scoped text search
```

It is a development starter, not production clinical software. It does not automatically identify a patient from a document, perform handwriting OCR, extract clinical facts, or create medical recommendations.

## Prerequisites

- Java 17+
- Maven 3.9+
- An AllegroGraph repository, for example `patient-kg`

Set the repository SPARQL endpoint and credentials:

```bash
export AGRAPH_SPARQL_ENDPOINT='http://localhost:10035/catalogs/root/repositories/patient-kg/sparql'
export AGRAPH_USERNAME='admin'
export AGRAPH_PASSWORD='patientkg'
```

Run:

```bash
mvn spring-boot:run
```

## Try it

Use a de-identified document only.

```bash
curl -F 'file=@sample-note.pdf' http://localhost:8080/api/patients/patient-123/documents

curl 'http://localhost:8080/api/patients/patient-123/search?text=metformin'
```

The current search uses standard SPARQL `CONTAINS`, which is suitable for a small proof of concept.

## Native AllegroGraph full-text search

For larger collections, create an AllegroGraph freetext index for `https://example.org/kg/text`. AllegroGraph supports built-in transactionally maintained text indexes, and SPARQL `fti:match` / `fti:matchExpression` can query them with phrase, Boolean, wildcard, and fuzzy matching.

Create and manage the index through AGWebView, the Java API, or `agtool`. Restrict it to patient-document chunk text. Then replace the `CONTAINS` filter with an `fti:match` query, while retaining the patient graph/identifier restriction. Do not expose an unrestricted repository-wide text-search endpoint.

## Next changes

1. Configure Tesseract OCR for scans.
2. Retain PDF page and bounding-box information.
3. Add an authentication and patient-authorization layer before real patient data.
4. Add candidate versus clinician-verified clinical facts.
5. Create a native AllegroGraph freetext index when `CONTAINS` is no longer sufficient.
