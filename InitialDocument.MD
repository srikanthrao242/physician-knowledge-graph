# Patient Clinical Knowledge Graph — Initial Design

## 1. Goal and first version

Build a secure, patient-centric application that accepts physician documents (typed PDFs, scanned PDFs, images, and handwritten notes), extracts clinical information, and stores verified information in a knowledge graph. A physician can then explore a patient's longitudinal history with SPARQL or natural-language queries, inspect supporting evidence, and author or approve future care recommendations.

The application is clinical decision support. It must not autonomously diagnose, prescribe, or issue patient-specific "do" and "don't" instructions. A licensed, authorized clinician reviews evidence and approves any clinical recommendation.

The first MVP supports:

- PDF, PNG, JPG, and JPEG upload;
- native PDF text extraction and OCR for scans/images;
- patient matching using a stable identifier such as MRN/UUID;
- extraction of conditions, observations, medications, allergies, procedures, and follow-ups;
- clinician verification of extracted facts;
- storage of verified RDF facts in AllegroGraph;
- patient-focused SPARQL and natural-language queries;
- evidence-aware graph and timeline visualizations.

Every fact must remain traceable to an immutable source document, page, text chunk, and (for scanned notes) image region.

## 2. Architecture

```text
React application
  ├─ Secure document upload and ingestion status
  ├─ Patient record, timeline, source-document viewer
  ├─ Clinical extraction review queue
  ├─ Natural-language query and read-only SPARQL editor
  └─ Graph viewer (VivaGraphJS) for bounded patient subgraphs

Java / Spring Boot backend
  ├─ Authentication, authorization, patient-level access checks
  ├─ Document storage and asynchronous ingestion jobs
  ├─ PDF/image extraction, OCR, and layout processing
  ├─ Patient matching and duplicate/ambiguity handling
  ├─ Clinical entity and relation extraction
  ├─ Validation, review workflow, provenance, and audit logging
  ├─ AllegroGraph RDF access, SPARQL validation, and query APIs
  └─ Natural-language-to-safe-SPARQL and evidence-backed summaries

AllegroGraph
  ├─ RDF triples, named graphs, and provenance
  ├─ SPARQL endpoint
  └─ optional inference, full-text indexes, and vector capabilities
```

Store original PDF/image files in encrypted object storage or an encrypted filesystem, not as graph triples. Store the file URI, content hash, MIME type, extraction status, and provenance links in AllegroGraph.

## 3. Technology choices

| Area | Recommendation |
|---|---|
| Backend | Java 21 + Spring Boot |
| RDF integration | AllegroGraph Java client through RDF4J |
| Graph database | AllegroGraph |
| PDF/image extraction | Apache Tika + PDFBox |
| OCR | Tesseract through Apache Tika; evaluate handwriting OCR separately |
| Clinical extraction | Structured-output LLM or clinical NLP, always server-side validated |
| Terminology | MeSH initially; RxNorm, SNOMED CT, ICD, or local terminologies where licensed/appropriate |
| Frontend | React + TypeScript + Vite |
| Graph visualization | VivaGraphJS |
| Asynchronous work | Spring jobs initially; RabbitMQ/Kafka when needed |
| Original-file storage | S3-compatible storage, MinIO, or encrypted filesystem for MVP |
| Local deployment | Docker Compose |

## 4. Clinical data model

Use FHIR concepts as the application model and map them to RDF. The primary patient record is the centre of the graph.

```text
Patient
  ├─ Encounter
  │   └─ ClinicalDocument
  │       └─ Page / TextChunk / handwritten region
  ├─ Condition
  ├─ Observation (vitals, laboratory value, finding)
  ├─ Medication / MedicationRequest
  ├─ Allergy
  ├─ Procedure
  ├─ CarePlan / Follow-up
  └─ Clinician-authored Recommendation
```

Core relationships include:

```text
Document            → belongsToPatient → Patient
Document            → documents       → Encounter
Observation         → subject         → Patient
Condition           → subject         → Patient
MedicationRequest   → subject         → Patient
ClinicalFact        → derivedFrom     → TextChunk / Document
Recommendation      → forPatient      → Patient
Recommendation      → authoredBy      → Practitioner
```

Use a stable internal patient URI such as `https://example.org/patient/{uuid}`. Do not merge patients using a name alone.

## 5. Data states and clinical safety

The system must distinguish four states:

1. **Original document** — immutable uploaded PDF/image.
2. **Extracted candidate** — OCR/AI output; not clinical truth.
3. **Verified clinical fact** — approved by an authorized clinician.
4. **Clinician-authored recommendation** — advice or care-plan content reviewed and signed by a clinician.

Default clinical queries must use verified facts only. Candidate facts may be visible in a review workflow but must be clearly labelled as unverified.

Mandatory review applies to patient-identity ambiguity, handwritten medication/dose/frequency, allergies, diagnoses, critical laboratory values, abnormal vital signs, and any start/stop/change instruction.

## 6. Document ingestion

1. Upload PDF/image.
2. Validate MIME type, size, malware policy, and checksum.
3. Encrypt and store the immutable original file.
4. Create an `INGESTING` document record and asynchronous job.
5. Extract metadata: file name, page count, author if available, creation date, MIME type.
6. Extract text:
   - native extraction for computer-generated PDFs;
   - OCR for scanned PDFs and images;
   - handwriting OCR where configured, with lower initial trust.
7. Preserve page structure, bounding boxes, and image regions where available.
8. Divide text into page-aware chunks.
9. Identify patient MRN/UUID and match it to one patient.
10. Stop for manual review if the identifier is missing, invalid, or matches multiple patients.
11. Create baseline RDF resources for the document, pages, chunks, and source locations.
12. Mark the document `EXTRACTED`, `PARTIALLY_EXTRACTED`, `NEEDS_REVIEW`, or `FAILED`.

Do not block the upload HTTP request while extraction runs. The UI should display progress and the final ingestion state.

## 7. Knowledge extraction

For each text chunk, extract candidate clinical facts:

- patient and encounter identifiers;
- physician/practitioner and organization;
- conditions/diagnoses;
- symptoms and findings;
- observations: vital signs, laboratory values, units, reference ranges, dates;
- medications: drug, dose, route, frequency, duration, status/action;
- allergies and adverse reactions;
- procedures and investigations;
- care-plan items, restrictions, follow-ups, and referrals.

### Extraction pipeline

```text
Text chunk + page/image coordinates
  → entity recognition
  → terminology normalization
  → controlled-relation extraction
  → evidence and confidence validation
  → candidate clinical fact
  → clinician review when required
  → verified RDF fact in the patient's graph
```

Only permit a controlled set of predicates initially:

```text
hasCondition
hasObservation
hasAllergy
hasMedication
hasProcedure
hasFollowUp
hasCarePlanItem
authoredBy
occurredDuring
derivedFrom
```

Require structured JSON output from any AI extraction system. Server-side validation must verify the entity type, allowed predicate, data type/unit, source quote, source location, patient identifier, and confidence. Reject an extraction when its evidence text is not present in the original chunk.

### Example

Source text:

> Ravi Kumar, MRN 12345. BP 160/100. Known diabetes. Continue metformin 500 mg twice daily. Follow low-salt diet. Review after 2 weeks.

Candidate extraction:

```json
{
  "patientReference": { "mrn": "12345", "matchConfidence": 1.0 },
  "conditions": [
    { "name": "Diabetes mellitus", "evidence": "Known diabetes" }
  ],
  "observations": [
    {
      "type": "Blood pressure",
      "systolic": 160,
      "diastolic": 100,
      "unit": "mmHg",
      "evidence": "BP 160/100"
    }
  ],
  "medications": [
    {
      "drug": "Metformin",
      "dose": "500 mg",
      "frequency": "twice daily",
      "action": "continue",
      "evidence": "Continue metformin 500 mg twice daily"
    }
  ],
  "carePlanItems": [
    { "text": "Follow low-salt diet", "evidence": "Follow low-salt diet" },
    { "type": "Follow-up", "interval": "2 weeks", "evidence": "Review after 2 weeks" }
  ]
}
```

## 8. RDF and provenance model

Store candidate and approved data in different named graphs:

```text
https://example.org/graph/patients/{patientId}/candidates
https://example.org/graph/patients/{patientId}/verified
```

Example of an approved observation with source evidence:

```turtle
@prefix kg: <https://example.org/kg/> .
@prefix fhir: <http://hl7.org/fhir/> .

kg:bp-observation-1 a fhir:Observation ;
  kg:subject kg:patient-123 ;
  kg:effectiveDate "2026-10-26"^^xsd:date ;
  kg:systolic 160 ;
  kg:diastolic 100 ;
  kg:unit "mmHg" ;
  kg:derivedFrom kg:document-456-page-1-chunk-2 ;
  kg:evidenceText "BP 160/100" ;
  kg:confidence 0.96 ;
  kg:verificationStatus kg:Verified ;
  kg:verifiedBy kg:practitioner-9 .
```

Never store only a bare clinical triple without its source, extraction version, verification state, and timestamps.

## 9. Query and insight workflow

Provide two query modes.

### SPARQL mode

Authorized clinicians can use a read-only SPARQL editor with templates, syntax highlighting, timeouts, result limits, and a "show as graph" action. Permit `SELECT`, `ASK`, and `CONSTRUCT` only for normal users. Disallow update operations, `LOAD`, unrestricted federation, and arbitrary service calls.

Example questions:

- Show blood-pressure readings over the last six months.
- List active medications, doses, source document, and last verification date.
- Show all recorded allergies and their evidence.
- What has changed since the previous encounter?
- Which approved follow-up actions are overdue?

### Natural-language mode

```text
Physician question
  → determine permitted patient scope
  → retrieve ontology/schema examples
  → generate read-only SPARQL
  → validate and limit the query
  → execute against verified graph
  → show result, generated SPARQL, evidence, and limitations
```

Natural-language answers must cite source documents/pages and must distinguish documented facts from missing data or inference.

## 10. Recommendations and "dos and don'ts"

The application may surface chart evidence, trends, existing clinician-approved plans, and guideline references available to the organization. It may draft a candidate summary or reminder for clinician review.

It must not autonomously diagnose, prescribe, alter medication, or issue patient-specific instructions. A clinician must review, edit if needed, and sign any recommendation before it becomes part of the patient record.

```text
Verified clinical facts + approved policies/guidelines
  → evidence-backed draft or reminder
  → clinician review and signature
  → approved recommendation in patient graph
```

## 11. Visualization

Visualize only a bounded patient subgraph, never the full repository. The backend returns nodes and edges with type, label, source count, confidence, verification status, and source-document references.

Initial UI views:

- patient timeline of encounters, conditions, observations, and medication changes;
- graph of a selected condition/medication and related evidence;
- source PDF/image preview with the supporting page and highlighted text/image region;
- filters for date, fact type, verification status, document, and confidence;
- node/edge detail panel with evidence and reviewer information.

Use clear visual states: verified facts are solid; candidates are dashed and labelled; unverified handwritten extraction requires review.

## 12. Security, privacy, and auditability

Before processing real patient data, implement:

- authentication, MFA where required, and role-based access;
- patient-level and organization-level authorization checks;
- encryption in transit and at rest;
- audit records for document access, queries, corrections, exports, and recommendation approval;
- immutable source files and versioned facts;
- session expiry, secrets management, backups, retention, and deletion policies;
- a policy preventing patient data from being sent to external OCR/LLM providers without the required contractual, regional, and legal controls.

Applicable health-data laws depend on jurisdiction and deployment. Obtain privacy, security, clinical-governance, and legal review before production use.

## 13. Delivery phases

### Phase 0 — Governance and sample data

- Define jurisdiction, users, roles, retention, consent, and audit requirements.
- Collect de-identified representative clinical notes, scans, and expected physician questions.
- Define the initial data model and clinical review policy.

### Phase 1 — Typed/scanned document proof of concept

- Run AllegroGraph locally.
- Implement Spring Boot connection using RDF4J.
- Upload a typed PDF and scanned PDF.
- Match patient by MRN.
- Extract BP, a condition, medication, and follow-up.
- Review the extracted values.
- Store verified RDF facts with page-level evidence.
- Render a patient timeline and small graph.

### Phase 2 — Clinical review workflow

- Add candidate/verified named graphs.
- Add clinician review, corrections, approval, and audit records.
- Add terminology normalization and data-quality rules.
- Add read-only SPARQL templates.

### Phase 3 — Natural-language queries and visualization

- Add safe natural-language-to-SPARQL.
- Require evidence citations in every answer.
- Add VivaGraphJS subgraph exploration and document highlighting.
- Evaluate against a clinician-reviewed test-question set.

### Phase 4 — Handwritten notes and production hardening

- Evaluate handwriting OCR with representative de-identified notes.
- Add field-level confidence and mandatory review rules.
- Add monitoring, retries, backup/restore drills, load tests, and security review.

## 14. First concrete MVP

Build this single path first:

```text
Typed/scanned physician note
  → patient matched by MRN
  → extract BP, condition, medication, and follow-up
  → clinician verifies facts
  → store facts and evidence in AllegroGraph
  → query: "What changed since the last visit?"
  → display patient timeline, graph, and source page
```

Add handwritten clinical notes only after this typed/scanned workflow, review process, provenance model, and security controls are working reliably.

## 15. Implementation status (2026-10-26)

| Area | Status |
|---|---|
| PDF/image upload, Tika text extraction | Done |
| Patient matching by MRN | Done for one labelled MRN per document; multi-MRN documents are not yet rejected or split |
| Page-aware chunking | Sentence-aware chunks (≤ 600 characters); page numbers not yet kept |
| Clinical fact extraction | Done with a local Ollama model; facts stored only when their evidence quote is found in the chunk |
| Candidate vs verified facts | Facts stored as `kg:Unverified` in the patient graph; review workflow and separate verified graph not started |
| Natural-language-to-safe-SPARQL | Done: model writes query parts, server scopes them to the patient graph and blocks updates/federation |
| Evidence-cited answers | Done: answers cite `[file, chunk N]`; UI shows generated SPARQL and rows |
| External LLM use (§12) | Avoided: Ollama runs locally |
| Timeline, graph visualization, OCR, auth, audit | Not started |

