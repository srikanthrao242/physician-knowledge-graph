# RDF data model: how documents and facts are stored in AllegroGraph

This describes the triples the backend writes today. The code that writes them is `AllegroGraphClient.storeDocument` (documents and chunks) and `AllegroGraphClient.storeFacts` (clinical facts).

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
| `kg:status` | yes | `"present"`, `"negated"` (document says it is absent, e.g. "denies chest pain"), or `"past"` (history or stopped) |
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

- its type is one of the six classes and its status one of the three values;
- `name` is not empty;
- `evidenceText` is at least 3 characters and appears **verbatim** in the chunk (case and whitespace are ignored). This keeps the model from inventing facts that the document does not state.
- the evidence actually states the fact: it contains the fact's value, or a meaningful word of its name (compared by its first five letters, so "diabetic" supports "Diabetes"). Common clinical abbreviations such as BP, NKDA, HTN, and HbA1c count as their expansion. This rejects facts like a medication named "Synthetic Sample" with evidence "NOT A REAL PATIENT RECORD".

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

## Differences from the design document

`InitialDocument.MD` §8 describes the target model. The current implementation differs in these ways:

| Design | Current |
|---|---|
| Separate `…/candidates` and `…/verified` graphs per patient | One graph per patient; facts carry `kg:verificationStatus kg:Unverified` |
| FHIR classes (`fhir:Observation`) | `kg:` classes |
| Structured values (`kg:systolic 160`, typed dates, units) | Values, frequencies, and dates are strings as written |
| Provenance to page and image region | Provenance to chunk only (page numbers are not kept yet) |
| `kg:confidence`, `kg:verifiedBy` | Not stored yet |
