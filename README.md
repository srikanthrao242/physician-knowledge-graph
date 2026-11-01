# Physician Knowledge Graph

Upload physician documents, store their text and extracted clinical facts in AllegroGraph, and ask questions about one patient in a chat UI. Everything runs locally: the language model is served by Ollama, so document text is not sent to any external service.

```text
PDF/image ─► Spring Boot (patient-kg-mvp) ─► AllegroGraph
                │  Tika text extraction, MRN detection, sentence-aware chunks
                │  Ollama extracts clinical facts per chunk (evidence-checked)
                │  then assigns ICD-10-CM / ICD-11 / ICD-10-PCS / HCPCS / LOINC codes to them
                ▼
React chat UI (patient-kg-web) ─► question ─► Ollama writes SPARQL ─► server scopes/validates ─► AllegroGraph
                                ◄─ cited answer ◄─ Ollama reads result rows ◄──────────────────────┘
```

| Folder | What it is |
|---|---|
| `patient-kg-mvp/` | Spring Boot backend (Java 17, port 8080) |
| `patient-kg-web/` | React + Vite UI (port 5173, proxies `/api` to 8080) |
| `InitialDocument.MD` | Full design: data model, safety rules, phases |
| `SIMPLE_MVP_IMPLEMENTATION.md` | What the MVP implements and what it leaves out |
| `docs/RDF_DATA_MODEL.md` | How documents, chunks, clinical facts, and code systems are stored as triples |
| `docs/SEARCH_AND_PLATFORM_DECISIONS.md` | How codes are searched (`fti:match`), whether vector search is worth adding, AllegroGraph Free limits, and AllegroGraph vs AWS Neptune |
| `scripts/download-terminology.sh` | Downloads the medical code systems (ICD-10-CM, ICD-10-PCS, HCPCS, ICD-11) |
| `terminology/` | Downloaded code-system files (git-ignored, not committed) |

Use de-identified test documents only.

## Run it

Start these in order, each in its own terminal.

### 1. AllegroGraph (port 10035)

```bash
cd patient-kg-mvp
export AGRAPH_SUPER_PASSWORD='patientkg'
docker compose up -d
```

Create a repository named `patient-kg` in AGWebView (http://localhost:10035) if it does not exist yet.

### 2. Ollama (port 11434)

Use the Ollama desktop app or an Ollama Docker container, then pull the model once (about 4.7 GB):

```bash
ollama pull qwen2.5:7b
# If Ollama runs in Docker:
docker exec <ollama-container> ollama pull qwen2.5:7b
```

Check that it is available: `curl http://localhost:11434/api/tags` should list `qwen2.5:7b`.

### 3. Backend (port 8080)

```bash
cd patient-kg-mvp
export AGRAPH_SPARQL_ENDPOINT='http://localhost:10035/catalogs/root/repositories/patient-kg/sparql'
export AGRAPH_USERNAME='admin'
export AGRAPH_PASSWORD='patientkg'
mvn spring-boot:run
```

Or run `PatientKgApplication` from IntelliJ with the same environment variables. Restart the backend after any Java or `application.yml` change.

### 4. UI (port 5173)

```bash
cd patient-kg-web
npm install      # first time only
npm run dev
```

Open **http://localhost:5173**. Always open the UI through this address: opening `index.html` directly or through IntelliJ's preview cannot reach `/api` and shows "Could not reach the backend".

## Medical code systems (one-time setup)

The diagnosis, procedure, and lab code systems are loaded into AllegroGraph once, and again only when a new version is released. They are stored in their own graphs (`https://example.org/graph/terminology/{system}/{version}`), separate from patient data; see `docs/RDF_DATA_MODEL.md`.

| System | Used for | Version | Source | Updated |
|---|---|---|---|---|
| ICD-10-CM | Diagnoses (US) | FY2027 | CDC, by script | Every 1 October |
| ICD-10-PCS | Inpatient procedures (US) | FY2027 | CMS via the Internet Archive, by script | Every 1 October |
| HCPCS Level II | Outpatient procedures, supplies, services (US) | 2026-10 | CMS via the Internet Archive, by script | Quarterly |
| ICD-11 MMS | Diagnoses (WHO) | 2026-01 | WHO, by script | Yearly |
| LOINC | Lab tests and vital signs | 2.83 | loinc.org, **by hand** (free account) | Twice a year |

CPT is not included: it needs a paid AMA license. Do not use CPT codes from free websites.

### 1. Download the files

```bash
scripts/download-terminology.sh
```

This downloads ICD-10-CM, ICD-10-PCS, HCPCS, and ICD-11 into `terminology/`, checks each file's SHA-256, and unzips it. It is safe to run again. cms.gov blocks requests from outside the US, so the CMS files come from the Internet Archive's exact copies of the official cms.gov files; the checksums confirm they are unchanged.

For **LOINC**, sign in at https://loinc.org/downloads/ (a free account; accept the license), download the **LOINC Table File (CSV)**, and save the zip as `terminology/loinc/Loinc_<version>.zip`, for example `terminology/loinc/Loinc_2.83.zip`. Then run `scripts/download-terminology.sh` again: it unpacks only the main table (the full zip unpacks to about 1 GB). The LOINC license does not allow the files to be republished, which is one reason `terminology/` is git-ignored.

### 2. Load them into AllegroGraph

AllegroGraph must be running, with the same environment variables as the backend. The backend does not need to be running; the load starts the app without its web server and exits when done.

```bash
cd patient-kg-mvp
export AGRAPH_SPARQL_ENDPOINT='http://localhost:10035/catalogs/root/repositories/patient-kg/sparql'
export AGRAPH_USERNAME='admin'
export AGRAPH_PASSWORD='patientkg'
mvn package
java -jar target/patient-kg-mvp-0.0.1-SNAPSHOT.jar --load-terminology=all
# or: mvn spring-boot:run -Dspring-boot.run.arguments=--load-terminology=all
```

Load only some systems with a comma-separated list: `--load-terminology=icd10cm,loinc` (keys: `icd10cm`, `icd10pcs`, `hcpcs`, `icd11`, `loinc`).

Loading everything adds about 314,000 codes (3.2 million triples) and took about 15 minutes with AllegroGraph in Docker. For each system the loader logs the codes parsed and loaded. After loading, it checks that the code count matches the file and that known codes exist (for example `E11.22`, `0DTJ4ZZ`, `G0008`, `5A11`, `4548-4`), and stops with an error if not. A version becomes the current one only after these checks pass.

### Updating to a new version

1. Download the new release, for example with new URLs and checksums in `scripts/download-terminology.sh`, or a new LOINC zip.
2. Run the load for that system, for example `--load-terminology=icd10cm`. The new version gets its own graph and becomes current; the old graph stays until you drop it, so codes already assigned with the old version still resolve.
3. Reloading the same version replaces its graph; nothing is duplicated.

### Check the load

In AGWebView, run this against the `patient-kg` repository:

```sparql
PREFIX kg: <https://example.org/kg/>
SELECT ?system ?version ?codes ?loadedAt WHERE {
  GRAPH <https://example.org/graph/terminology> {
    ?v kg:codeSystem ?system ; kg:version ?version ; kg:codeCount ?codes ; kg:loadedAt ?loadedAt ; kg:current true .
  }
} ORDER BY ?system
```

Codes are searched with the free-text index `terminology`, for example LOINC codes for HbA1c:

```sparql
PREFIX fti: <http://franz.com/ns/allegrograph/2.2/textindex/>
PREFIX kg: <https://example.org/kg/>
SELECT ?value ?display WHERE {
  GRAPH <https://example.org/graph/terminology/loinc/2.83> {
    ?code fti:match ("hemoglobin a1c" "terminology") ; kg:codeValue ?value ; kg:display ?display .
  }
} LIMIT 10
```

### How codes reach patients

Codes are assigned when a document is uploaded, not when a question is asked. After each chunk's clinical facts are extracted, the background job assigns codes to them: conditions get ICD-10-CM and ICD-11 codes, procedures ICD-10-PCS and HCPCS codes, and lab tests and vital signs LOINC codes. A code written in the document next to the fact ("ICD-10: E11.9") is used when it exists; otherwise the fact name is searched in the loaded code system and the local model picks one of the candidates found, or none. It can only pick a real candidate, so it cannot invent a code. Negated and uncertain facts ("no history of stroke", "rule out heart failure") are never coded. Codes chosen by the model are stored as **suggested** and unverified.

Chat then reads the stored codes: answers show them next to each fact, and questions such as "What are his diagnosis codes?", "LOINC code for the HbA1c?", or "Does he have E11.22?" are answered from them.

If the code systems are loaded after documents were uploaded, click **Extract facts**: it also codes the facts of documents that have no codes yet. See `docs/RDF_DATA_MODEL.md` for how codes are stored.

## Use it

The UI is a single chat screen.

1. **Upload**: click 📎 and pick one or more PDF/JPG/PNG files, each of which contains a labelled identifier such as `MRN: 12345` or `Patient ID: DEMO-1001`. A file covering several patients is split by MRN, and uploading a file with the same name again replaces the earlier copy. The file is saved in about a second and the patient is selected automatically; clinical facts are then extracted in the background, with progress shown in the chat. You can ask questions while extraction runs.
2. **Ask**: type a question, or pick a suggestion. Answers show the medical codes assigned to each fact, marked *suggested* when the model chose them. Each answer cites `[file, chunk N]`; expand **SPARQL** and **rows** under an answer to see exactly what was run.
3. **Switch patient**: type another MRN at the top and click **Open**.
4. **Extract facts** (top bar): processes chunks that have no facts or no codes yet, such as documents uploaded before fact extraction existed, before the code systems were loaded, or while Ollama was unavailable.

## Speed

Run Ollama as the native macOS app rather than in Docker when possible. Docker on macOS cannot use the Apple GPU, so a 7B model runs on the CPU: about 45 s per chunk for fact extraction and over a minute per chat answer. The native app uses the GPU and is typically several times faster. Docker's default memory limit can also get the model killed (`llama-server process no longer running`); give Docker at least 10 GB or use the native app.

## Configuration

| Setting (`application.yml`) | Environment variable | Default | Purpose |
|---|---|---|---|
| `app.chunk-size` | | `600` | Maximum characters per text chunk; chunks contain whole sentences |
| `app.chat.ollama-url` | `OLLAMA_URL` | `http://localhost:11434` | Ollama server |
| `app.chat.model` | `OLLAMA_MODEL` | `qwen2.5:7b` | Model for fact extraction, SPARQL, and answers |
| `app.chat.max-result-rows` | | `15` | `LIMIT` added to every generated query |
| `terminology.root` | `TERMINOLOGY_ROOT` | `../terminology` | Folder with the downloaded code-system files, relative to where the backend runs |

## Troubleshooting

| Symptom | Cause and fix |
|---|---|
| "Failed to fetch" / "Could not reach the backend" | UI not opened via `npm run dev`, or backend not running on 8080 |
| "fact extraction stopped … model … is not installed" | Run `ollama pull qwen2.5:7b`, then click **Extract facts** |
| "llama-server process no longer running" | Ollama ran out of memory; see **Speed** |
| "Could not reach Ollama" | Start the Ollama app or container |
| `AllegroGraph request failed: HTTP 401` | Check `AGRAPH_USERNAME` / `AGRAPH_PASSWORD` |
| Wrong or invented facts, answers that repeat the previous answer | Model too small (e.g. `llama3.2:1b`). Use `qwen2.5:7b`, then upload the file again: re-uploading replaces its chunks and facts |
| Upload rejected: "mentions more than one MRN" | One part of the file names two patients; upload each patient's document separately |
| Terminology load: "Missing folder …" or "No file matching …" | Run `scripts/download-terminology.sh`; for LOINC, put the zip in `terminology/loinc/` and run the script again |
| Terminology load: "LOINC table not extracted" | Run `scripts/download-terminology.sh` to unpack the LOINC zip |
| Terminology load: "expected N codes … but found M" or "spot-check codes missing" | The load was interrupted or the file is not the expected format; run the load for that system again |
| `scripts/download-terminology.sh`: checksum `FAILED` | The download is incomplete or changed; delete that file and run the script again |
