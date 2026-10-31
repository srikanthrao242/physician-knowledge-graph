# Code search, vector search, and the database platform

Notes and decisions about how medical codes are searched, whether vector search is worth adding, and whether AllegroGraph Free can carry the project or a move to a licensed AllegroGraph or AWS Neptune is needed. Findings are from tests run on 2026-10-28 against the local AllegroGraph 9.0.3 (Docker) with the code systems from `scripts/download-terminology.sh` loaded.

## Summary

| Question | Answer |
|---|---|
| How are codes searched? | AllegroGraph's free-text index (`fti:match`) finds candidate codes by words; `ClinicalCoder` ranks them in Java; the local LLM picks one candidate or none |
| Is vector search useful? | Yes, mainly for matching facts to codes when the words differ ("tiredness" vs "fatigue", "appendectomy" vs "Resection of Appendix"), and for the chat's keyword fallback. It does not replace the graph |
| Would vectors make uploads faster? | No. Upload time is LLM extraction; vectors add an embedding step. They only save the occasional "rewrite the term" LLM call in coding |
| Can AllegroGraph Free hold the project? | Not the 20,000-document test: Free is limited to 5 million triples, and the code systems alone use about 3.2 million |
| Is the AllegroGraph vector store in the Free edition? | Not confirmed. Ask Franz before relying on it |
| Recommendation | Demo: stay on AllegroGraph Free. 20K test and production: Neptune Database + Amazon OpenSearch on AWS, or a paid AllegroGraph license if its built-in features are wanted. Fix upload speed separately either way |

## 1. `fti:match`: how codes are searched today

`fti:match` is AllegroGraph's **full-text search inside SPARQL** (FTI = free-text index). It finds resources whose literal values contain given words, using an index built in advance, instead of scanning every value with `FILTER(CONTAINS(...))`, which is slow over 314,000 code titles and only matches exact characters.

**Index creation**, once, by `TerminologyLoader` through `AllegroGraphClient.ensureFreetextIndex`:

```text
PUT /repositories/patient-kg/freetext/indices/terminology
    ?predicate=<https://example.org/kg/display>
    &predicate=<https://example.org/kg/shortDisplay>
    &predicate=<https://example.org/kg/synonym>
    &wordFilter=stem.english&minimumWordSize=2
```

Every word in those predicates' values is indexed under its English stem ("hemoglobins" → "hemoglobin"). AllegroGraph keeps the index up to date as statements are added. Patient facts use `kg:name`, not these predicates, so patient text is not in this index.

**Query**, in `ClinicalCoder.searchAllWords`:

```sparql
PREFIX fti: <http://franz.com/ns/allegrograph/2.2/textindex/>
PREFIX kg: <https://example.org/kg/>
SELECT ?value ?display WHERE {
  GRAPH <https://example.org/graph/terminology/loinc/2.83> {
    ?c fti:match ("hemoglobin a1c" "terminology") ;   # search text, index name
       kg:codeValue ?value ;
       kg:display ?display .
  }
}
```

`fti:match` is a "magic property": it looks like a triple pattern but runs as an index lookup that binds `?c` to every resource with a matching indexed value. The rest of the query is ordinary SPARQL.

**Behaviour, as tested:**

| Behaviour | Example |
|---|---|
| Words are combined with AND | "diabetic peripheral neuropathy" → 0 results (no title has all three words) |
| `\|` means OR | "diabetic \| neuropathy" → many results |
| `*` is a suffix wildcard | "diabet\* neuropath\*" → E11.40, E13.43, … |
| Stemming | "hemoglobins" finds "hemoglobin"; "hypertension" also matches "hypertensive" |
| No relevance score or ranking | "hypertension" returns hundreds of codes in arbitrary order |
| Fast | 50–400 ms per query over the 314,000 codes |
| Words, not meaning | "tiredness" does not find "fatigue"; "appendectomy" does not find "Resection of Appendix" |

`fti:match` is **AllegroGraph-specific**, not standard SPARQL. Other stores have their own equivalents (Neptune sends full-text search to Amazon OpenSearch; Apache Jena uses `text:query` with Lucene). In this codebase it is used only in `ClinicalCoder.searchAllWords()` and `AllegroGraphClient.ensureFreetextIndex()`.

## 2. How `ClinicalCoder` turns word matches into candidates

Because `fti:match` has no ranking, `ClinicalCoder.search()` does the following:

1. **Search words**: the fact name in lower case, without grammar words and without severity or laterality words that match unrelated codes ("mild", "increased", "both", "bilateral", …).
2. **All words first**: one `fti:match` with all words. If that finds fewer than 3 codes, the search is repeated with each word left out in turn.
3. **Filters**: billable codes only for ICD-10-CM, ICD-10-PCS, ICD-11 (leaf, not extension codes), and HCPCS; `ACTIVE` codes only for LOINC.
4. **Up to 500 matches per query**, since they come back unordered, ranked in Java:
   1. score: 2 points per fact word found in the title or short name (also inside a longer word, as "neuropathy" in "polyneuropathy"), 1 point when only its first five letters match ("diabetic" and "diabetes");
   2. for ICD codes, general titles first ("essential", "primary", "unspecified", "NOS"). Not for LOINC, whose titles use "unspecified" for other things ("collected for unspecified duration");
   3. LOINC's common-test rank (more common tests first);
   4. shorter titles first.
5. **Top 8** go to the LLM, which can only choose one of them or `NONE` (a JSON-schema enum). Low-confidence choices are not stored.
6. **No candidates at all**: one LLM call per chunk rewrites the fact names into the code system's own vocabulary, and the search runs again.

**Effect of the ranking rules, measured on real data** (first version → current version):

| Fact | First version | Current top candidates |
|---|---|---|
| Hypertension (ICD-10-CM) | I10 not among the first 60 unordered matches; the model chose I15.0 *Renovascular hypertension* | I27.0, **I10**, I27.20, I15.9 |
| Hypertension (ICD-11) | BA00.Z missing; model chose DA21.20 *Hypertensive peristalsis* (low confidence) | DB98.7Z, BB01.Z, BA04.Z, **BA00.Z** |
| Increased tiredness (ICD-10-CM) | Model chose H40.819 *Glaucoma with increased episcleral venous pressure* (low) | No word match ("tiredness" is not in ICD-10-CM titles), so the rewrite step runs |
| Chronic kidney disease stage 3a | – | **N18.31**, N18.30, … |
| Diabetic peripheral neuropathy | – | **E11.40**, E10.40, E13.40, … |
| HbA1c (LOINC) | Measurement-device codes (41960-6 …) | **4548-4**, 17856-6, 41995-2, … |
| Creatinine (LOINC) | Urine tests | **2160-0**, 3097-3, 35591-7, 2161-8 |
| LDL cholesterol (LOINC) | – | 13457-7 (calculated), 2089-1, 14155-6, 18262-6 (direct): genuinely ambiguous, so the model should pick none or give low confidence |
| Laparoscopic appendectomy (ICD-10-PCS) | – | No word match, so the rewrite step runs |
| Influenza vaccine (HCPCS) | – | **G0008**, Q2039, … |

The remaining weakness is the words-not-meaning rows: they cost an extra LLM call (5–45 s on the development Mac) and depend on the model producing the right formal term.

## 3. Is vector search useful here?

Vector search compares meaning (embeddings) instead of words. AllegroGraph has a vector store since 8.2 (`llm:nearestNeighbor`), with Ollama supported as the embedder; `nomic-embed-text` is already installed in the local Ollama.

**Where it helps:**

| Case | Free-text search now | Vector search |
|---|---|---|
| "Increased tiredness" (ICD-10-CM) | Nothing | R53.83 *Other fatigue* |
| "Laparoscopic appendectomy" (ICD-10-PCS) | Nothing | 0DTJ4ZZ *Resection of Appendix, Percutaneous Endoscopic Approach* |
| "HbA1c" (LOINC) | Needed short names in the ranking | 4548-4 by meaning |
| "Hypertension" | Hundreds of unordered matches, custom ranking rules | Results ordered by similarity |
| Chat: "How are his kidneys?" | `CONTAINS` keyword fallback misses "eGFR 56, creatinine 1.4" | Finds that chunk |

**Where it does not help:** exact lookups (codes written in the document, "does he have E11.22?", checking that a code exists); patient facts with negation, status, and dates, which are the graph's job; and the final choice between close codes (I10 vs I15.9, LDL calculated vs direct), which still needs the LLM.

**Upload speed:** vectors do not make uploads faster. Upload time is the LLM extraction (about 8 calls per document). Vectors add an embedding step per chunk; they only save the occasional rewrite call in coding. Speed comes from a GPU-served LLM, parallel workers, larger extraction windows, and the coding cache.

**Costs and risks:**

1. Licence: whether AllegroGraph Free includes the vector store is not confirmed (see section 4).
2. Memory: about 314,000 code embeddings of 768 dimensions is roughly 1 GB more. AllegroGraph already uses 4–5 GB of the 7.6 GB Docker VM.
3. A one-time embedding run of the code titles with the local model (tens of minutes, to be measured).
4. For chat over chunks, results must be limited to the patient's graph, since nearest-neighbour search covers the whole store. Codes are shared reference data, so this does not apply to them.

**Proposed spike (1–2 days), if pursued:** embed ICD-10-CM and LOINC titles; on a fixed list of about 30 facts (the demo note and the failures above), measure how often the right code is in the top 8 with free-text only, vectors only, and both combined. Wire the winner into `ClinicalCoder.search()` only, which is the only method that would change.

## 4. AllegroGraph Free edition limits

AllegroGraph's editions page lists the Free edition at **5 million triples**; Enterprise is unlimited.

| Content | Triples |
|---|---|
| Code systems (ICD-10-CM, ICD-10-PCS, HCPCS, ICD-11, LOINC) | ≈ 3.2 million |
| One document (chunks, facts, codes), estimated from the demo note | ≈ 500–1,000 |
| 20,000 documents | ≈ 10–20 million |

The Free edition has room for only a few thousand more documents, and the 20,000-document test does not fit, with or without vectors. Most of the space goes to the code systems, which are reference data.

Whether the Free edition includes the vector store and LLM features is **not confirmed**: the 2026 product sheet lists vector storage as a product feature, and only an unofficial forum post says the free version is "fully featured (5 million triple limit)". Vectors would also count against the same space and memory.

## 5. AWS Neptune compared with AllegroGraph

| | AllegroGraph Free | AllegroGraph licensed | AWS Neptune Database |
|---|---|---|---|
| Size limit | 5 million triples | Unlimited | No triple limit |
| The app's SPARQL | Works | Works | SPARQL 1.1 with named graphs: most queries carry over |
| Code search (`fti:match`) | Built in | Built in | Not built in: Neptune integrates with Amazon OpenSearch for full-text search, with different query syntax |
| Vector search | Not confirmed | Yes | Not in Neptune Database; use Amazon OpenSearch (vectors and text in one service), or Neptune Analytics, which queries with openCypher only (no SPARQL), meaning a rewrite |
| Bulk loading | `/statements` (used now) | Same | Neptune bulk loader from S3: suits 20K documents and the code systems |
| Operations | Self-run in Docker | Self-run | Managed: backups, replicas, scaling |
| Fits the S3 ingestion requirement | Separate | Separate | Native |
| Cost | Free | Licence (quote from Franz) | Instances or serverless capacity per hour, plus OpenSearch (AWS pricing calculator) |
| Extras lost by moving | – | – | GraphTalker, AllegroGraph's built-in LLM and vector features |

**What a move to Neptune changes in this codebase:**

| Part | Change |
|---|---|
| Documents, chunks, facts, codings, chat SPARQL, per-patient graphs | None or minor |
| Code search: `ClinicalCoder.searchAllWords()` (`fti:match`) | Rewrite against Amazon OpenSearch |
| Text index: `AllegroGraphClient.ensureFreetextIndex()` | Replace with Neptune-to-OpenSearch replication, or load code systems straight into OpenSearch |
| Bulk loading: `AllegroGraphClient.addNQuads()` (`/statements`) | Neptune bulk loader from S3 |
| Authentication: Basic auth | AWS IAM request signing (SigV4) |

Estimated effort: about 1–2 weeks, mostly the search part.

## 6. Recommendation

1. **Demo, now**: stay on AllegroGraph Free. It works and is within the limit for a handful of documents.
2. **20K-document test and production**:
   - On AWS (already needed for S3 ingestion): **Neptune Database + Amazon OpenSearch**. Neptune holds the patient graph; OpenSearch holds the code-system search and vectors (code titles and chunks), which also keeps the 3.2 million code-system triples out of the graph.
   - **Licensed AllegroGraph** only if its built-in features (GraphTalker, built-in vectors and LLM) are specifically wanted; compare a Franz quote with Neptune's running cost.
3. **Upload speed** is fixed separately, whatever the database: GPU-served LLM, parallel workers, larger extraction windows, coding cache.
4. If Neptune is chosen, first put the AllegroGraph-specific parts (code search, bulk load, authentication) behind an interface, then add an OpenSearch-based code search.

## Open questions

- Does AllegroGraph Free include the vector store and LLM features? (Ask Franz.)
- Price of a licensed AllegroGraph versus Neptune + OpenSearch for the expected data size.
- Is AWS the target cloud, and is a self-hosted LLM required in production, or is a managed one acceptable?

## Sources

- [AllegroGraph editions (Free: 5 million triples)](https://allegrograph.com/allegrograph-editions/)
- [AllegroGraph 8 feature sheet, 2026](https://allegrograph.com/wp-content/uploads/2026/01/AllegroGraph-v8-1-20-26.pdf)
- [AllegroGraph: vector databases and RAG](https://franz.com/agraph/support/documentation/vector-dbs-and-rag.html)
- [AllegroGraph: LLM embedding / vector store](https://agraph.franz.com/agraph/support/documentation/llmembed.html)
- [Amazon Neptune: full-text search with Amazon OpenSearch Service](https://docs.aws.amazon.com/neptune/latest/userguide/full-text-search.html)
- [Amazon Neptune Analytics: openCypher over RDF graphs](https://aws.amazon.com/about-aws/whats-new/2024/08/amazon-neptune-analytics-opencypher-queries-graphs)
- [AWS: vector and graph hybrid queries with Neptune Analytics](https://aws.amazon.com/blogs/database/improving-generative-ai-accuracy-with-vector-and-graph-search-hybrid-queries/)
