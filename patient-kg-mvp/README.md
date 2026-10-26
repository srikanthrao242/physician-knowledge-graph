# Patient KG MVP

This is the smallest backend vertical slice for the project:

```text
PDF/image upload → Apache Tika text extraction → MRN detection
→ split into sentence-aware chunks (≤ 600 characters) → store document/chunks in AllegroGraph
→ local LLM extracts candidate clinical facts per chunk (evidence-checked) → stored as RDF
→ chat: question → local LLM writes SPARQL → server scopes/validates it → AllegroGraph → LLM writes a cited answer
```

It is a development starter, not production clinical software. It does not perform handwriting OCR or create medical recommendations, and extracted facts are unverified candidates (`kg:verificationStatus kg:Unverified`) until a clinician review workflow exists.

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

Install [Ollama](https://ollama.com) (free, runs locally, so patient text never leaves the machine) and pull the default model (about 4.7 GB; with Ollama in Docker use `docker exec <container> ollama pull qwen2.5:7b`):

```bash
ollama pull qwen2.5:7b
# optional overrides
export OLLAMA_URL='http://localhost:11434'
export OLLAMA_MODEL='qwen2.5:7b'
```

Run:

```bash
mvn spring-boot:run
```

## API

| Method | Path | Purpose |
|---|---|---|
| `POST` | `/api/documents` | Upload (`file`); patient detected from the MRN in the text |
| `GET` | `/api/jobs/{jobId}` | Progress of a background fact-extraction job |
| `POST` | `/api/patients/{patientId}/documents` | Upload (`file`) for an explicit patient |
| `GET` | `/api/patients/{patientId}/search?text=` | Keyword search over chunk text |
| `POST` | `/api/patients/{patientId}/chat` | Natural-language question → SPARQL → cited answer |
| `POST` | `/api/patients/{patientId}/extract-facts` | Queue extraction for chunks that have no facts |

Uploads store the document and chunks, then return immediately with `chunksStored` and a `jobId`. Fact extraction runs in a single background worker, one chunk and one Ollama request at a time. `GET /api/jobs/{jobId}` returns `status` (`QUEUED`, `RUNNING`, `DONE`, `FAILED`), `chunksDone`/`chunksTotal`, `factsStored`, `factsRejected`, and `error`. A failed job leaves the document stored; `extract-facts` resumes from the chunks that still have no facts. Job progress is kept in memory and is lost when the backend restarts.

## Try it

Use a de-identified document only.

```bash
curl -F 'file=@sample-note.pdf' http://localhost:8080/api/patients/patient-123/documents

curl 'http://localhost:8080/api/patients/patient-123/search?text=metformin'
```

The current search uses standard SPARQL `CONTAINS`, which is suitable for a small proof of concept.

Ask a natural-language question:

```bash
curl -H 'Content-Type: application/json' \
  -d '{"question": "What medications is the patient taking?", "history": []}' \
  http://localhost:8080/api/patients/patient-123/chat
```

The response contains `answer`, the executed `sparql`, `columns`/`rows`, and `sources` (file and chunk).

Extract facts for documents uploaded before fact extraction existed:

```bash
curl -X POST http://localhost:8080/api/patients/patient-123/extract-facts
```

## Chunking

Extracted text is split into chunks of at most `app.chunk-size` characters (default 600). Chunks contain whole sentences, so a value such as `BP 160/100` is never split between chunks; titles and initials (`Dr. K. Rao`, `No. 5`) and decimals (`7.5`) are not treated as sentence ends. Only a single sentence longer than the limit is split, at a word boundary. Smaller chunks give the local model less text per extraction call and make answer citations more precise, at the cost of one Ollama call per chunk during upload. Documents stored before a chunk-size change keep their old chunks until they are uploaded again.

## Clinical facts in the graph

The full triple layout, with every class, predicate, and example queries, is in [`docs/RDF_DATA_MODEL.md`](../docs/RDF_DATA_MODEL.md).


Each chunk is sent to the local model, which returns Conditions, Medications, Observations, Allergies, Procedures, and Follow-ups with a verbatim evidence quote. A fact is stored only if that quote is found in the chunk text:

```turtle
kg:fact-… a kg:ClinicalFact, kg:Medication ;
  kg:name "Metformin" ; kg:value "500 mg" ; kg:frequency "twice daily" ; kg:status "present" ;
  kg:evidenceText "Continue metformin 500 mg twice daily" ;
  kg:derivedFrom kg:chunk-… ;
  kg:verificationStatus kg:Unverified ; kg:extractedBy "ollama:qwen2.5:7b" .
kg:patient-123 kg:hasMedication kg:fact-… .
```

## Natural-language query safety

The model only writes the SELECT projection, the WHERE body, and ORDER/GROUP BY. `PatientSparqlBuilder` wraps the body in `GRAPH <patient graph>`, adds `LIMIT`, and rejects `GRAPH`, `SERVICE`, `FROM`, update keywords, comments, and unbalanced braces, so a generated query can only read the selected patient's graph. Chat queries prefer extracted facts and fall back to chunk-text search when no facts match.

## Native AllegroGraph full-text search

For larger collections, create an AllegroGraph freetext index for `https://example.org/kg/text`. AllegroGraph supports built-in transactionally maintained text indexes, and SPARQL `fti:match` / `fti:matchExpression` can query them with phrase, Boolean, wildcard, and fuzzy matching.

Create and manage the index through AGWebView, the Java API, or `agtool`. Restrict it to patient-document chunk text. Then replace the `CONTAINS` filter with an `fti:match` query, while retaining the patient graph/identifier restriction. Do not expose an unrestricted repository-wide text-search endpoint.

## Tests

```bash
mvn test
```

Covers the SPARQL safety builder, evidence checking for extracted facts, and sentence-aware chunking.

## Next changes

1. Handle documents containing more than one MRN (currently the first MRN wins; see `SIMPLE_MVP_IMPLEMENTATION.md`).
2. Add a document delete/replace endpoint so re-uploads do not duplicate chunks and facts.
3. Persist extraction jobs so progress survives a backend restart.
4. Configure Tesseract OCR for scans.
5. Retain PDF page and bounding-box information.
6. Add an authentication and patient-authorization layer before real patient data.
7. Add the clinician review workflow that moves facts from `kg:Unverified` to verified.
8. Create a native AllegroGraph freetext index when `CONTAINS` is no longer sufficient.
