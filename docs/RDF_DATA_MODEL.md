# RDF data model: how documents and facts are stored in AllegroGraph

This describes the triples the backend writes today. The code that writes them is `AllegroGraphClient.storeDocument` (documents and chunks) and `AllegroGraphClient.storeFacts` (clinical facts), and `TerminologyLoader` (medical code systems).

## Namespaces and graphs

| Prefix | IRI | Used for |
|---|---|---|
| `kg:` | `https://example.org/kg/` | All classes, predicates, and resources |
| `xsd:` | `http://www.w3.org/2001/XMLSchema#` | Datatypes (`xsd:dateTime`) |

**One named graph per patient**: `https://example.org/graph/patients/{patientId}` (prefix configurable with `AGRAPH_GRAPH_URI`). A file that covers several patients is split by MRN on upload, and each patient's part is stored as a separate `kg:Document` in that patient's graph. Every triple about a patient, including documents, chunks, and facts, is written into that patient's graph. Chat queries are wrapped in `GRAPH <that graph> { … }`, so a query can never read another patient's data.

## Resources and URIs

| Resource | URI pattern | Created when |
|---|---|---|
| Patient | `kg:patient/{patientId}` | Referenced on upload (no triples of its own except `kg:has…` links) |
| Document | `kg:document/{documentId}` (UUID) | Upload; uploading the same file name again for the patient deletes the earlier document, its chunks, and their facts first |
| Text chunk | `kg:chunk/{documentId}/{chunkNumber}` (1-based) | Upload |
| Clinical fact | `kg:fact/{uuid}` | Background fact extraction |

The original file is not stored as triples; it is saved under `uploads/{patientId}/` and the graph keeps its file name.

## Overview

```text
kg:patient/DEMO-1001
   ▲  ▲          │
   │  │          └─ kg:hasMedication / kg:hasCondition / … ──► kg:fact/…  (kg:ClinicalFact)
   │  │                                                          │
   │  └── kg:belongsToPatient ── kg:chunk/{doc}/{n} ◄── kg:derivedFrom
   │                                   │
   └───── kg:belongsToPatient ── kg:document/{doc} ◄── kg:partOf
```

## Document and chunks (written on upload)

| Subject | Predicate | Object |
|---|---|---|
| Document | `rdf:type` | `kg:Document` |
| | `kg:belongsToPatient` | Patient |
| | `kg:fileName` | string, e.g. `"visit-note.pdf"` |
| | `kg:documentDate` | `xsd:date`, optional; read from a labelled header such as `Visit date:` or `Collected:`, otherwise the signature date. Numeric dates such as `03/04/2026` are ignored because their day and month order is ambiguous. `extract-facts` adds it to older documents. |
| Chunk | `rdf:type` | `kg:TextChunk` |
| | `kg:belongsToPatient` | Patient |
| | `kg:partOf` | Document |
| | `kg:chunkNumber` | integer, 1-based |
| | `kg:text` | extracted text, whole sentences, at most `app.chunk-size` (600) characters |
| | `kg:factsExtractedAt` | `xsd:dateTime`; added when fact extraction for this chunk finished, even if it found no facts. `extract-facts` processes only chunks without it. |

```turtle
@prefix kg: <https://example.org/kg/> .

GRAPH <https://example.org/graph/patients/DEMO-1001> {
  <https://example.org/kg/document/e22fc579-…> a kg:Document ;
      kg:belongsToPatient <https://example.org/kg/patient/DEMO-1001> ;
      kg:fileName "sample_physician_documents.pdf" .

  <https://example.org/kg/chunk/e22fc579-…/3> a kg:TextChunk ;
      kg:belongsToPatient <https://example.org/kg/patient/DEMO-1001> ;
      kg:partOf <https://example.org/kg/document/e22fc579-…> ;
      kg:chunkNumber 3 ;
      kg:text "No known medication allergies were reported … Blood pressure 118/76 mmHg …" ;
      kg:factsExtractedAt "2026-10-26T17:05:12Z"^^xsd:dateTime .
}
```

## Clinical facts (written by background extraction)

Each fact is typed twice: `kg:ClinicalFact`, plus exactly one specific class.

| Class | Patient link | `kg:name` holds | `kg:value` holds |
|---|---|---|---|
| `kg:Condition` | `kg:hasCondition` | diagnosis, problem, or symptom | (not used) |
| `kg:Medication` | `kg:hasMedication` | drug name | dose with unit |
| `kg:Observation` | `kg:hasObservation` | what was measured, e.g. "Blood pressure" | result with unit |
| `kg:Allergy` | `kg:hasAllergy` | substance | reaction |
| `kg:Procedure` | `kg:hasProcedure` | procedure or investigation | (not used) |
| `kg:FollowUp` | `kg:hasFollowUp` | advice, care-plan item, referral, review | (not used) |

| Predicate | Required | Object |
|---|---|---|
| `kg:factType` | yes | the class name as a string, e.g. `"Medication"` (convenient for display and grouping) |
| `kg:belongsToPatient` | yes | Patient |
| `kg:name` | yes | string, as written in the document |
| `kg:value` | no | string, e.g. `"500 mg"`, `"118/76 mmHg"` |
| `kg:frequency` | no | string, e.g. `"twice daily"` |
| `kg:date` | no | string, the date as written in the document |
| `kg:status` | yes | `"present"`, `"negated"` (document says it is absent, e.g. "denies chest pain"), `"past"` (history or stopped), or `"uncertain"` (possible, suspected, or to be ruled out, e.g. "rule out heart failure") |
| `kg:evidenceText` | yes | exact phrase from the chunk that states the fact |
| `kg:derivedFrom` | yes | the source chunk |
| `kg:verificationStatus` | yes | `kg:Unverified` (no clinician review workflow yet) |
| `kg:extractedBy` | yes | model that produced it, e.g. `"ollama:qwen2.5:7b"` |
| `kg:extractedAt` | yes | `xsd:dateTime` |

The patient also gets a direct link: `kg:patient/{id} kg:has{Type} kg:fact/{uuid}`.

```turtle
GRAPH <https://example.org/graph/patients/DEMO-1001> {
  <https://example.org/kg/fact/5b0d…> a kg:ClinicalFact, kg:Observation ;
      kg:factType "Observation" ;
      kg:belongsToPatient <https://example.org/kg/patient/DEMO-1001> ;
      kg:name "Blood pressure" ;
      kg:value "118/76 mmHg" ;
      kg:status "present" ;
      kg:evidenceText "Blood pressure 118/76 mmHg" ;
      kg:derivedFrom <https://example.org/kg/chunk/e22fc579-…/3> ;
      kg:verificationStatus kg:Unverified ;
      kg:extractedBy "ollama:qwen2.5:7b" ;
      kg:extractedAt "2026-10-26T17:05:12Z"^^xsd:dateTime .

  <https://example.org/kg/patient/DEMO-1001> kg:hasObservation <https://example.org/kg/fact/5b0d…> .
}
```

### Rules applied before a fact is stored

`ClinicalFactExtractor` drops a fact (counted as `factsRejected`) unless:

- its type is one of the six classes and its status one of the four values;
- `name` is not empty;
- `evidenceText` is at least 3 characters and appears **verbatim** in the chunk (case and whitespace are ignored). This keeps the model from inventing facts that the document does not state.
- the evidence actually states the fact: it contains the fact's value, or a meaningful word of its name (compared by its first five letters, so "diabetic" supports "Diabetes"). Common clinical abbreviations such as BP, NKDA, HTN, and HbA1c count as their expansion. This rejects facts like a medication named "Synthetic Sample" with evidence "NOT A REAL PATIENT RECORD".

Facts about family members ("father had a heart attack") are not extracted as the patient's facts.

### Medical codes on facts (written by background coding)

After a chunk's facts are stored, `ClinicalCoder` assigns codes from the loaded code systems (see [Terminology graphs](#terminology-graphs-code-systems)), and `AllegroGraphClient.storeCodings` writes them into the **patient's graph**, so chat queries can read them. Each code is a `kg:Coding` resource linked from its fact:

```turtle
GRAPH <https://example.org/graph/patients/482915> {
  <https://example.org/kg/fact/7c1e…> kg:hasCoding <https://example.org/kg/coding/0a9f…> .
  <https://example.org/kg/coding/0a9f…> a kg:Coding ;
      kg:code <https://example.org/code/icd10cm/I10> ;      # the code in the terminology graph
      kg:codeSystem "ICD-10-CM" ;
      kg:codeSystemVersion "FY2027" ;
      kg:codeValue "I10" ;
      kg:display "Essential (primary) hypertension" ;      # copied, because chat cannot read terminology graphs
      kg:codingSource "suggested" ;                         # or "document"
      kg:confidence "high" ;                                # high | medium
      kg:verificationStatus kg:Unverified ;
      kg:codedBy "ollama:qwen2.5:7b" ;
      kg:codedAt "2026-10-28T…"^^xsd:dateTime .

  <https://example.org/kg/chunk/{doc}/{n}> kg:codesAssignedAt "2026-10-28T…"^^xsd:dateTime .
}
```

| Fact type | Code systems |
|---|---|
| `Condition` | ICD-10-CM and ICD-11 |
| `Procedure` | ICD-10-PCS and HCPCS |
| `Observation` | LOINC |
| `Medication`, `Allergy`, `FollowUp` | not coded |

How a code is chosen, per fact and code system:

1. Facts with status `negated` or `uncertain` are never coded ("no history of stroke" must not get a stroke code).
2. **Written in the document**: a code right after its label in the sentence holding the fact's evidence ("ICD-10: E11.9", "LOINC 4548-4", "ICD-11: 5A11", "HCPCS G0008", "PCS 0DTJ4ZZ") is used if it exists in the loaded version. `kg:codingSource "document"`, confidence `high`.
3. **Cache**: a decision already made for the same code system version and fact name ("hypertension") is reused. The cache is in memory, so it starts empty when the backend restarts.
4. **Candidates**: the fact name is searched in the code system's free-text index (all words first, then with one word left out), keeping billable codes (ICD, HCPCS) or active codes (LOINC). Up to 8 candidates are ranked by how many of the name's words they contain, then by LOINC's common-test rank, then by shortness. If nothing is found, one LLM call per chunk rewrites the names into the code system's own vocabulary (for example "appendectomy" → "Resection of Appendix") and the search runs again.
5. **Choice**: one LLM call per chunk picks, for every fact, one of its candidates or `NONE`, with a confidence of high, medium, or low. The response schema only allows the candidate codes, and a code that is not among that fact's candidates is discarded, so the model cannot store a code that does not exist. Low-confidence choices are treated as `NONE`: no code is safer than a doubtful one. `kg:codingSource "suggested"`.

How `fti:match` behaves, measured candidate lists, and the vector-search and platform assessment are in `docs/SEARCH_AND_PLATFORM_DECISIONS.md`.

Searches leave out grammar words and words that match unrelated codes ("mild", "increased", "both", "bilateral"). Free-text matches come back unordered, so up to 500 are fetched and ranked in Java: 2 points per fact word found in the title, 1 point when only its first five letters match ("diabetic" and "diabetes"); then general titles ("essential", "primary", "unspecified") first; then shorter titles.

A chunk gets `kg:codesAssignedAt` once it has been coded, even if none of its facts got a code. Chunks with facts but without `kg:codesAssignedAt` (for example uploaded before the code systems were loaded, or where coding failed) are coded by **Extract facts** in the UI (`POST /api/patients/{id}/extract-facts`). Uploading a file again deletes its codings with its facts.

## Querying

Facts with their source document and chunk:

```sparql
PREFIX kg: <https://example.org/kg/>
SELECT ?name ?value ?frequency ?status ?evidence ?fileName ?chunkNumber
WHERE {
  GRAPH <https://example.org/graph/patients/DEMO-1001> {
    ?fact a kg:Medication ; kg:name ?name ; kg:status ?status ;
          kg:evidenceText ?evidence ; kg:derivedFrom ?chunk .
    OPTIONAL { ?fact kg:value ?value }
    OPTIONAL { ?fact kg:frequency ?frequency }
    ?chunk kg:chunkNumber ?chunkNumber ; kg:partOf ?document .
    ?document kg:fileName ?fileName .
  }
}
ORDER BY ?name
```

Fact counts by type for one patient:

```sparql
PREFIX kg: <https://example.org/kg/>
SELECT ?type (COUNT(?fact) AS ?facts)
WHERE { GRAPH <https://example.org/graph/patients/DEMO-1001> { ?fact a kg:ClinicalFact ; kg:factType ?type } }
GROUP BY ?type
```

Chunks still waiting for extraction:

```sparql
PREFIX kg: <https://example.org/kg/>
SELECT ?chunk
WHERE {
  GRAPH <https://example.org/graph/patients/DEMO-1001> {
    ?chunk a kg:TextChunk .
    FILTER NOT EXISTS { ?chunk kg:factsExtractedAt ?at }
  }
}
```

Run these in AGWebView (http://localhost:10035, repository `patient-kg`, Query tab).

## Terminology graphs (code systems)

Medical code systems are loaded by `TerminologyLoader` from the files that `scripts/download-terminology.sh` places in `terminology/` (git-ignored; LOINC is downloaded by hand from loinc.org). Run the load as a one-off command:

```bash
java -jar patient-kg-mvp.jar --load-terminology=all        # or e.g. --load-terminology=icd10cm,loinc
```

Each system and version has its own named graph, `https://example.org/graph/terminology/{system}/{version}`. Reloading a version replaces its graph; a new version loads next to the old one. Chat queries never read these graphs (they only read the patient's graph); they are for the coding stage.

| System (`kg:codeSystem`) | Graph key | Version loaded | Codes | What is loaded |
|---|---|---|---|---|
| ICD-10-CM | `icd10cm` | FY2027 | 98,403 | All entries; `kg:billable false` for category headers |
| ICD-10-PCS | `icd10pcs` | FY2027 | 80,174 | All entries; `kg:billable false` for table headers |
| HCPCS | `hcpcs` | 2026-10 | 7,448 | Level II codes not yet terminated; modifiers skipped |
| ICD-11 | `icd11` | 2026-01 | 35,664 | MMS categories; chapter X extension codes have `kg:isExtension "true"` and `kg:billable false` |
| LOINC | `loinc` | 2.83 | 92,388 | Active and trial codes of the laboratory and clinical classes |

Every code is one resource, `https://example.org/code/{system}/{code}`:

```turtle
GRAPH <https://example.org/graph/terminology/icd10cm/FY2027> {
  <https://example.org/code/icd10cm/E11.22> a kg:Code ;
      kg:codeSystem "ICD-10-CM" ;
      kg:codeSystemUri <http://hl7.org/fhir/sid/icd-10-cm> ;
      kg:codeValue "E11.22" ;
      kg:display "Type 2 diabetes mellitus with diabetic chronic kidney disease" ;
      kg:shortDisplay "Type 2 diabetes mellitus w diabetic chronic kidney disease" ;
      kg:billable true ;
      kg:parent <https://example.org/code/icd10cm/E11.2> .
}
```

System-specific statements: ICD-11 codes have `owl:sameAs` the WHO foundation entity, `kg:chapter`, `kg:isLeaf`, and `kg:codingNote`; HCPCS codes have `kg:addedDate`; LOINC codes have `kg:component`, `kg:property`, `kg:timeAspect`, `kg:specimen`, `kg:scale`, `kg:method`, `kg:loincClass`, `kg:classType` (`Laboratory` or `Clinical`), `kg:status`, `kg:exampleUnits`, `kg:commonTestRank`, and `kg:synonym` (consumer and display names).

Each load is recorded in `https://example.org/graph/terminology`, and only after its code count and spot-check codes are verified does it become the system's `kg:current` version:

```turtle
<https://example.org/codesystem/loinc/2.83> a kg:CodeSystemVersion ;
    kg:codeSystem "LOINC" ; kg:version "2.83" ;
    kg:graph <https://example.org/graph/terminology/loinc/2.83> ;
    kg:codeCount 92388 ; kg:sourceFile "Loinc.csv" ; kg:sourceSha256 "…" ;
    kg:loadedAt "…"^^xsd:dateTime ; kg:current true .
```

The free-text index `terminology` covers `kg:display`, `kg:shortDisplay`, and `kg:synonym`, with English stemming, for finding candidate codes:

```sparql
PREFIX fti: <http://franz.com/ns/allegrograph/2.2/textindex/>
PREFIX kg: <https://example.org/kg/>
SELECT ?value ?display WHERE {
  GRAPH <https://example.org/graph/terminology/loinc/2.83> {
    ?code fti:match ("hemoglobin a1c" "terminology") ; kg:codeValue ?value ; kg:display ?display .
  }
} LIMIT 10
```

### How the loader writes the triples

For each code system, `TerminologyLoader` runs four steps. The example follows ICD-10-CM `E11.22`.

**1. Read the release file** (`TerminologyParsers`). Each format has its own parser:

| System | File | Format |
|---|---|---|
| ICD-10-CM, ICD-10-PCS | `icd10cm-order-{year}.txt`, `icd10pcs_order_{year}.txt` | CMS fixed width: code at characters 7–13, valid flag at 15 (`1` = codeable, `0` = header), short title 17–76, long title from 78. ICD-10-CM codes are written without the dot, which the parser adds after the third character. A code's parent is the longest shorter code in the same file |
| HCPCS | `HCPC{year}_{month}_ANWEB*.txt` | CMS fixed width (see `HCPC*_recordlayout.txt`): code 1–5, record id 11, long description 12–91 continued on following record-id `4` lines, short description 92–119, termination date 285–292. Modifier records (`7`, `8`) and terminated codes are skipped |
| ICD-11 | `SimpleTabulation-ICD-11-MMS-en.txt` | WHO tab-separated file with quoted fields; the release is read from the `Version:` column header. Titles lose their leading `- ` depth markers; the parent column (a WHO foundation URI) is mapped back to the parent's code |
| LOINC | `LoincTable/Loinc.csv` | CSV with quoted fields that can contain commas and line breaks; the release comes from the zip name `Loinc_{version}.zip` |

```text
04315 E1122   1 Type 2 diabetes mellitus w diabetic chronic kidney disease   Type 2 diabetes mellitus with diabetic chronic kidney disease
│     │       │ │                                                            └─ long title (78–end)    → kg:display
│     │       │ └─ short title (17–76)                                                                  → kg:shortDisplay
│     │       └─ 1 = codeable                                                                           → kg:billable true
│     └─ code (7–13), dot added: E11.22                                                                 → kg:codeValue
└─ order number (not stored)
```

**2. Convert to one record shape.** Every parser returns `TerminologyCode(code, display, shortDisplay, billable, parent, sameAs, synonyms, attributes)`, so the rest of the loader treats all systems the same way. System-specific fields, such as LOINC's specimen and method, go in `attributes` and become `kg:{name}` literals.

**3. Write N-Quads** (`TerminologyLoader.appendCode`). Each field becomes one statement whose fourth element is the version graph:

```text
<https://example.org/code/icd10cm/E11.22> <http://www.w3.org/1999/02/22-rdf-syntax-ns#type> <https://example.org/kg/Code> <https://example.org/graph/terminology/icd10cm/FY2027> .
<https://example.org/code/icd10cm/E11.22> <https://example.org/kg/codeSystem> "ICD-10-CM" <https://example.org/graph/terminology/icd10cm/FY2027> .
<https://example.org/code/icd10cm/E11.22> <https://example.org/kg/codeSystemUri> <http://hl7.org/fhir/sid/icd-10-cm> <https://example.org/graph/terminology/icd10cm/FY2027> .
<https://example.org/code/icd10cm/E11.22> <https://example.org/kg/codeValue> "E11.22" <https://example.org/graph/terminology/icd10cm/FY2027> .
<https://example.org/code/icd10cm/E11.22> <https://example.org/kg/display> "Type 2 diabetes mellitus with diabetic chronic kidney disease" <https://example.org/graph/terminology/icd10cm/FY2027> .
<https://example.org/code/icd10cm/E11.22> <https://example.org/kg/shortDisplay> "Type 2 diabetes mellitus w diabetic chronic kidney disease" <https://example.org/graph/terminology/icd10cm/FY2027> .
<https://example.org/code/icd10cm/E11.22> <https://example.org/kg/billable> "true"^^<http://www.w3.org/2001/XMLSchema#boolean> <https://example.org/graph/terminology/icd10cm/FY2027> .
<https://example.org/code/icd10cm/E11.22> <https://example.org/kg/parent> <https://example.org/code/icd10cm/E11.2> <https://example.org/graph/terminology/icd10cm/FY2027> .
```

`kg:shortDisplay` is left out when it equals the display, and `kg:billable`, `kg:parent`, `owl:sameAs`, and `kg:synonym` only when the system provides them. A code with characters other than letters, digits, `.`, and `-` stops the load, so a misread file cannot produce broken URIs.

**4. Send in bulk, verify, and record the version:**

1. `DROP SILENT GRAPH` on the version graph, so reloading a version never duplicates statements.
2. Statements are sent in batches of 50,000 with `POST …/repositories/patient-kg/statements` and `Content-Type: text/x-nquads` (`AllegroGraphClient.addNQuads`). Patient data is written with SPARQL `INSERT DATA` because it is a few dozen triples at a time; for millions of statements the bulk endpoint is much faster and avoids request-size limits.
3. A `COUNT` of `kg:Code` in the graph must equal the number of codes parsed, and the system's spot-check codes (`CodeSystem.spotChecks`) must exist; otherwise the load stops with an error and the version does not become current.
4. A SPARQL update writes the `kg:CodeSystemVersion` record, with the SHA-256 of the parsed file, and moves `kg:current true` to it from the system's previous version.

The free-text index `terminology` is created before the first load if it does not exist (`AllegroGraphClient.ensureFreetextIndex`, `PUT …/freetext/indices/terminology`); AllegroGraph then indexes new statements as they arrive.

Statements per code, from the FY2027 / 2.83 load:

| System | Codes | Statements | Per code |
|---|---|---|---|
| ICD-10-CM | 98,403 | 742,430 | ≈ 7.5 |
| ICD-10-PCS | 80,174 | 618,156 | ≈ 7.7 |
| HCPCS | 7,448 | 59,422 | ≈ 8.0 |
| ICD-11 | 35,664 | 357,185 | ≈ 10.0 |
| LOINC | 92,388 | 1,464,857 | ≈ 15.9 |

## Differences from the design document

`InitialDocument.MD` §8 describes the target model. The current implementation differs in these ways:

| Design | Current |
|---|---|
| Separate `…/candidates` and `…/verified` graphs per patient | One graph per patient; facts carry `kg:verificationStatus kg:Unverified` |
| FHIR classes (`fhir:Observation`) | `kg:` classes |
| Structured values (`kg:systolic 160`, typed dates, units) | Values, frequencies, and dates are strings as written |
| Provenance to page and image region | Provenance to chunk only (page numbers are not kept yet) |
| `kg:confidence`, `kg:verifiedBy` | Not stored yet |
