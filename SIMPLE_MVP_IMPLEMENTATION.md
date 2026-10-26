# Simple Implementation: Document/Image to AllegroGraph to Patient Text Search

## Scope

Implement this path before adding a UI, handwriting extraction, medical AI, graph visualization, or natural-language-to-SPARQL.

```text
Physician selects a patient
  → uploads one document/image
  → backend extracts text
  → backend stores document/chunks for that patient in AllegroGraph
  → physician searches text for that selected patient
  → UI/API returns the matching source document and chunk
```

The supplied `patient-kg-mvp` Spring Boot project implements this first path.

## API

```text
POST /api/patients/{patientId}/documents  (multipart form field: file)
GET  /api/patients/{patientId}/search?text=metformin
```

The patient is selected before upload. This is deliberately safer than trying to infer patient identity from a handwritten document.

## Stored graph data

Each upload creates a `Document` and one or more `TextChunk` resources in a named graph for the patient.

```turtle
kg:document-456 kg:belongsToPatient kg:patient-123 ;
  kg:fileName "visit-note.pdf" .

kg:chunk-456-1 a kg:TextChunk ;
  kg:belongsToPatient kg:patient-123 ;
  kg:partOf kg:document-456 ;
  kg:chunkNumber 1 ;
  kg:text "Patient has diabetes. Continue metformin." .
```

## Text-query options in AllegroGraph

### First MVP: SPARQL `CONTAINS`

The project uses `CONTAINS(LCASE(STR(?chunkText)), ...)`. It is easy to understand and sufficient for a small trial.

### Next: AllegroGraph native freetext index

Yes. AllegroGraph includes a native freetext index and exposes it through its Java APIs and SPARQL magic properties, including `fti:match` and `fti:matchExpression`. It supports phrase, Boolean, wildcard, and fuzzy text queries. Create an index only for the `kg:text` predicate, then keep the patient restriction in every query.

Example shape:

```sparql
PREFIX kg: <https://example.org/kg/>
PREFIX fti: <http://franz.com/ns/allegrograph/2.2/textindex/>

SELECT ?document ?chunkText
WHERE {
  GRAPH <https://example.org/graph/patients/patient-123> {
    ?chunk kg:belongsToPatient kg:patient-123 ;
           kg:partOf ?document ;
           kg:text ?chunkText .
    ?chunkText fti:match "metformin" .
  }
}
LIMIT 50
```

Confirm the exact index name/configuration and the current AllegroGraph version before enabling this query in production.

## Not in this MVP

- automatic patient matching;
- Tesseract or handwriting OCR setup;
- extraction of diagnoses, doses, or allergies;
- clinician review workflow;
- natural-language clinical answers;
- production authorization, audit, or compliance controls.

Those are the next stages after the upload, extraction, storage, and patient-scoped search path is demonstrated with de-identified documents.
