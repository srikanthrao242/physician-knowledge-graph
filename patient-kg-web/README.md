# Patient KG web test UI

Small React/Vite UI for testing the Spring Boot service on port 8080.

```bash
npm install
npm run dev
```

Open `http://localhost:5173`. Vite proxies `/api` requests to `http://localhost:8080`.

Use only de-identified test documents. Enter a patient ID, upload a PDF/image, then search extracted text for that same patient.
