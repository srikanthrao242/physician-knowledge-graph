# Patient KG web UI

React/Vite UI for the Spring Boot service on port 8080.

```bash
npm install
npm run dev
```

Open `http://localhost:5173`. Vite proxies `/api` requests to `http://localhost:8080`, so the UI only works when opened through this dev server (not by opening `index.html` directly). Ollama and AllegroGraph must also be running; see the top-level `README.md`.

Use only de-identified test documents.

## Screen

One chat screen:

- **Top bar**: patient MRN (type one and click **Open**), and **Extract facts** to backfill documents that have no extracted facts yet.
- **📎 upload**: the backend detects the MRN, saves the document, and returns immediately; fact extraction runs in the background, and its progress is shown in the chat by polling `/api/jobs/{jobId}`.
- **Chat**: answers cite `[file, chunk N]`, with source chips and expandable **SPARQL** and **rows**. Follow-up questions use the last four turns as context; opening another MRN clears the conversation.

## API used

| Method | Path | Purpose |
|---|---|---|
| `POST` | `/api/documents` | Upload; patient detected from the MRN in the text; returns `jobId` |
| `GET` | `/api/jobs/{jobId}` | Fact-extraction progress: `status`, `chunksDone`/`chunksTotal`, `factsStored`, `error` |
| `POST` | `/api/patients/{mrn}/chat` | `{question, history}` → `{answer, sparql, explanation, columns, rows, sources}` |
| `POST` | `/api/patients/{mrn}/extract-facts` | Queue extraction for chunks without facts; returns `jobId` |
