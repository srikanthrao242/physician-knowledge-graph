# Physician Knowledge Graph

Upload physician documents, store their text and extracted clinical facts in AllegroGraph, and ask questions about one patient in a chat UI. Everything runs locally: the language model is served by Ollama, so document text is not sent to any external service.

```text
PDF/image ─► Spring Boot (patient-kg-mvp) ─► AllegroGraph
                │  Tika text extraction, MRN detection, sentence-aware chunks
                │  Ollama extracts clinical facts per chunk (evidence-checked)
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
| `docs/RDF_DATA_MODEL.md` | How documents, chunks, and clinical facts are stored as triples |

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

## Use it

The UI is a single chat screen.

1. **Upload**: click 📎 and pick a PDF/JPG/PNG that contains a labelled identifier such as `MRN: 12345` or `Patient ID: DEMO-1001`. A file covering several patients is split by MRN, and uploading a file with the same name again replaces the earlier copy. The file is saved in about a second and the patient is selected automatically; clinical facts are then extracted in the background, with progress shown in the chat. You can ask questions while extraction runs.
2. **Ask**: type a question, or pick a suggestion. Each answer cites `[file, chunk N]`; expand **SPARQL** and **rows** under an answer to see exactly what was run.
3. **Switch patient**: type another MRN at the top and click **Open**.
4. **Extract facts** (top bar): processes chunks that have no facts yet, such as documents uploaded before fact extraction existed or uploads where Ollama was unavailable.

## Speed

Run Ollama as the native macOS app rather than in Docker when possible. Docker on macOS cannot use the Apple GPU, so a 7B model runs on the CPU: about 45 s per chunk for fact extraction and over a minute per chat answer. The native app uses the GPU and is typically several times faster. Docker's default memory limit can also get the model killed (`llama-server process no longer running`); give Docker at least 10 GB or use the native app.

## Configuration

| Setting (`application.yml`) | Environment variable | Default | Purpose |
|---|---|---|---|
| `app.chunk-size` | | `600` | Maximum characters per text chunk; chunks contain whole sentences |
| `app.chat.ollama-url` | `OLLAMA_URL` | `http://localhost:11434` | Ollama server |
| `app.chat.model` | `OLLAMA_MODEL` | `qwen2.5:7b` | Model for fact extraction, SPARQL, and answers |
| `app.chat.max-result-rows` | | `15` | `LIMIT` added to every generated query |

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
