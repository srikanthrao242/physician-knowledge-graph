import { useState } from 'react';

function readableError(error) { return error?.message || 'Something went wrong. Check that the backend is running on port 8080.'; }

async function readResponse(response) {
  const body = await response.json().catch(() => ({}));
  if (!response.ok) throw new Error(body.error || `Request failed with status ${response.status}`);
  return body;
}

export default function App() {
  const [activeView, setActiveView] = useState('upload');
  const [patientId, setPatientId] = useState('');
  const [file, setFile] = useState(null);
  const [uploadState, setUploadState] = useState({ status: 'idle', message: '' });
  const [searchText, setSearchText] = useState('');
  const [searchState, setSearchState] = useState({ status: 'idle', matches: [], message: '' });

  async function uploadDocument(event) {
    event.preventDefault();
    if (!file) return setUploadState({ status: 'error', message: 'Choose a PDF or image before uploading.' });
    setUploadState({ status: 'loading', message: 'Extracting text and checking the MRN…' });
    const formData = new FormData();
    formData.append('file', file);
    try {
      const result = await readResponse(await fetch('/api/documents', { method: 'POST', body: formData }));
      setPatientId(result.patientId);
      setSearchState({ status: 'idle', matches: [], message: '' });
      setUploadState({ status: 'success', message: `${result.fileName} stored for MRN ${result.patientId}; ${result.chunksStored} text chunk${result.chunksStored === 1 ? '' : 's'} extracted.` });
    } catch (error) { setUploadState({ status: 'error', message: readableError(error) }); }
  }

  async function searchDocuments(event) {
    event.preventDefault();
    if (!patientId) return setSearchState({ status: 'error', matches: [], message: 'Upload a document with one detected MRN before searching.' });
    if (!searchText.trim()) return setSearchState({ status: 'error', matches: [], message: 'Enter a word or phrase to search.' });
    setSearchState({ status: 'loading', matches: [], message: 'Searching patient documents…' });
    try {
      const query = new URLSearchParams({ text: searchText.trim() });
      const result = await readResponse(await fetch(`/api/patients/${encodeURIComponent(patientId)}/search?${query}`));
      setSearchState({ status: 'success', matches: result.matches || [], message: `${result.matches?.length || 0} matching text chunk${result.matches?.length === 1 ? '' : 's'}.` });
    } catch (error) { setSearchState({ status: 'error', matches: [], message: readableError(error) }); }
  }

  return <main className="app-shell">
    <aside className="side-menu">
      <div className="brand"><span className="brand-mark">P</span><span>Patient<br />graph</span></div>
      <nav aria-label="Application sections">
        <button className={activeView === 'upload' ? 'active' : ''} onClick={() => setActiveView('upload')}>Ingest document</button>
        <button className={activeView === 'search' ? 'active' : ''} onClick={() => setActiveView('search')}>Patient search</button>
        <button className="muted" disabled>Timeline <small>soon</small></button>
        <button className="muted" disabled>Knowledge graph <small>soon</small></button>
      </nav>
      <div className="patient-context">
        <p className="section-label">Detected patient</p>
        {patientId ? <><strong>MRN {patientId}</strong><span>Document-scoped context</span></> : <><strong>Not identified</strong><span>Upload a document to detect MRN</span></>}
      </div>
      <p className="environment"><span className="status-dot" /> Local development</p>
    </aside>
    <section className="main-content">
      {activeView === 'upload'
        ? <UploadView file={file} setFile={setFile} onSubmit={uploadDocument} uploadState={uploadState} />
        : <SearchView patientId={patientId} searchText={searchText} setSearchText={setSearchText} onSubmit={searchDocuments} searchState={searchState} />}
      <footer>This prototype stores extracted text in AllegroGraph. Clinical facts require later verification before use in care decisions.</footer>
    </section>
  </main>;
}

function UploadView({ file, setFile, onSubmit, uploadState }) {
  return <section className="task-view" aria-labelledby="upload-heading">
    <header className="page-header"><p className="eyebrow">01 / Ingest</p><h1 id="upload-heading">Upload clinical document</h1><p>Text is extracted first. The document is stored only when one patient identifier is detected.</p></header>
    <form className="upload-form" onSubmit={onSubmit}>
      <label className="file-picker" htmlFor="document-file"><span className="file-icon">↥</span><span><strong>{file ? file.name : 'Choose a document'}</strong><small>{file ? `${Math.ceil(file.size / 1024)} KB selected` : 'PDF, JPG, JPEG, or PNG'}</small></span><input id="document-file" type="file" accept="application/pdf,image/png,image/jpeg" onChange={(event) => setFile(event.target.files?.[0] || null)} /></label>
      <button type="submit" disabled={uploadState.status === 'loading'}>{uploadState.status === 'loading' ? 'Processing…' : 'Extract and store'}</button>
    </form>
    <div className="rule-note"><strong>Required identifier</strong><span>Include one labelled identifier, such as <code>MRN: 12345</code>, <code>M.R. No: 12345</code>, or <code>Patient ID: 12345</code>.</span></div>
    <StatusMessage state={uploadState} />
  </section>;
}

function SearchView({ patientId, searchText, setSearchText, onSubmit, searchState }) {
  return <section className="task-view" aria-labelledby="search-heading">
    <header className="page-header"><p className="eyebrow">02 / Retrieve</p><h1 id="search-heading">Search patient documents</h1><p>{patientId ? `Search extracted text for MRN ${patientId}.` : 'Upload a document to establish the patient context.'}</p></header>
    <form className="search-form single-task" onSubmit={onSubmit}><label className="sr-only" htmlFor="search-text">Search patient documents</label><input id="search-text" value={searchText} onChange={(event) => setSearchText(event.target.value)} placeholder="e.g. metformin, blood pressure" disabled={!patientId} /><button type="submit" disabled={searchState.status === 'loading' || !patientId}>{searchState.status === 'loading' ? 'Searching…' : 'Search'}</button></form>
    <StatusMessage state={searchState} />
    {searchState.matches.length > 0 && <ol className="results" aria-label="Search results">{searchState.matches.map((match) => <li key={`${match.documentUri}-${match.chunkNumber}`}><div className="result-meta"><strong>{match.fileName}</strong><span>Chunk {match.chunkNumber}</span></div><p>{match.text}</p></li>)}</ol>}
  </section>;
}

function StatusMessage({ state }) { return state.status === 'idle' ? null : <p className={`status-message ${state.status}`}>{state.message}</p>; }
