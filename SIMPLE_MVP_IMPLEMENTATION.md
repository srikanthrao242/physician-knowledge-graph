# Simple Implementation: Document/Image to AllegroGraph to Patient Text Search

## Scope

This path was implemented first (stage 1). Fact extraction and natural-language chat were added afterwards (stage 2, below).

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

## Stage 2 (implemented): facts and natural-language chat

Implemented on 2026-10-26, all with a local Ollama model (`qwen2.5:7b` by default) so no document text leaves the machine.

```text
Upload
  → Tika text → MRN detected from labelled identifier (POST /api/documents)
  → sentence-aware chunks (≤ 600 characters) stored as kg:TextChunk
  → per chunk, the model returns candidate facts with a verbatim evidence quote
  → server keeps a fact only if the quote is found in the chunk
  → facts stored as kg:ClinicalFact + kg:Condition / kg:Medication / kg:Observation /
    kg:Allergy / kg:Procedure / kg:FollowUp, kg:derivedFrom the chunk, kg:Unverified

Chat (POST /api/patients/{id}/chat)
  → model writes the SELECT list, WHERE body, and ORDER/GROUP BY as JSON
  → PatientSparqlBuilder wraps the body in GRAPH <patient graph>, adds LIMIT,
    rejects GRAPH/SERVICE/FROM/updates/comments/unbalanced braces
  → one retry with the error if the query is rejected or fails
  → fact query empty → retry as chunk-text search
  → model writes the answer from the result rows only, citing [file, chunk N]
```

The UI is a single chat screen: 📎 uploads a document (extraction progress appears in the chat), answers show the generated SPARQL and raw rows, and **Extract facts** backfills documents uploaded before this stage.

## Known limitations

- **One MRN per document is assumed.** `PatientIdentifierService` takes the first MRN found; the check that rejects documents with several MRNs is commented out. `sample_physician_documents.pdf` contains `DEMO-1001` and a discharge summary for `DEMO-1002`, so the whole file, and the facts from DEMO-1002's section, are stored under DEMO-1001. Re-enable the check or split documents per patient before relying on answers.
- **No delete or replace.** Uploading the same file again duplicates its chunks and facts.
- **Extraction is slow on CPU.** Fact extraction runs in the background, one model call per chunk; with Ollama in Docker on macOS (no GPU) that is about 45 s per chunk.
- **Facts are unverified.** All extracted facts are `kg:Unverified`; there is no clinician review workflow yet.
- **Small local model.** A 7B model can miss facts or write imperfect SPARQL. The evidence check and query validator limit the damage, and the UI shows the query and rows behind every answer.

## Still not in this MVP

- Tesseract or handwriting OCR setup;
- clinician review workflow and verified-facts graph;
- terminology normalization (RxNorm, SNOMED CT);
- graph visualization and timeline;
- production authorization, audit, or compliance controls.
