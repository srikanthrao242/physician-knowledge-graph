import { useEffect, useRef, useState } from 'react';

const SUGGESTED_QUESTIONS = [
  'What medications is the patient taking?',
  'What are the diagnoses?',
  'What were the vital signs?',
  'What follow-up was advised?'
];

function readableError(error) {
  if (error instanceof TypeError) return 'Could not reach the backend. Open the app with "npm run dev" at http://localhost:5173 and check that the Spring Boot service is running on port 8080.';
  return error?.message || 'Something went wrong. Check that the backend is running on port 8080.';
}

async function readResponse(response) {
  const body = await response.json().catch(() => ({}));
  if (!response.ok) throw new Error(body.error || `Request failed with status ${response.status}`);
  return body;
}

const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));
const plural = (count, word) => `${count} ${word}${count === 1 ? '' : 's'}`;

// sessionStorage survives a page reload but is cleared when the tab closes, so patient text does not stay in the browser.
const SESSION_KEY = 'patient-kg-session';

/** The saved conversation. A running job can be followed again; any other request in progress ended with the old page. */
function restoreSession() {
  let saved = {};
  try {
    saved = JSON.parse(sessionStorage.getItem(SESSION_KEY)) || {};
  } catch {
    // A damaged session starts empty.
  }
  const messages = (saved.messages || []).map((message) => (message.status === 'loading' && !message.jobId
    ? { ...message, status: 'error', text: `${message.text} The page was reloaded before this finished, so check the result and try again if needed.` }
    : message));
  return { patientId: saved.patientId || '', messages };
}

export default function App() {
  const [restored] = useState(restoreSession);
  const [patientId, setPatientId] = useState(restored.patientId);
  const [messages, setMessages] = useState(restored.messages);
  const [thinking, setThinking] = useState(false);
  const [uploading, setUploading] = useState(false);
  const nextId = useRef(Math.max(0, ...restored.messages.map((message) => message.id)) + 1);
  const resumedJobs = useRef(false);

  useEffect(() => {
    if (resumedJobs.current) return;
    resumedJobs.current = true;
    restored.messages.filter((message) => message.status === 'loading')
      .forEach((message) => followJob(message.jobId, message.id, message.label));
  }, []);

  useEffect(() => {
    try {
      sessionStorage.setItem(SESSION_KEY, JSON.stringify({ patientId, messages }));
    } catch {
      // Too large to save: the conversation still works, it just will not survive a reload.
    }
  }, [patientId, messages]);

  // Selected files that have not been sent yet cannot be recovered after a reload, so the browser asks first.
  useEffect(() => {
    if (!uploading) return undefined;
    const warn = (event) => event.preventDefault();
    window.addEventListener('beforeunload', warn);
    return () => window.removeEventListener('beforeunload', warn);
  }, [uploading]);

  function addMessage(message) {
    const id = nextId.current++;
    setMessages((current) => [...current, { id, ...message }]);
    return id;
  }

  function updateMessage(id, changes) {
    setMessages((current) => current.map((message) => (message.id === id ? { ...message, ...changes } : message)));
  }

  function changePatient(nextPatientId) {
    setPatientId(nextPatientId);
    setMessages([]);
  }

  /** Polls a fact-extraction job and keeps one notice message up to date with its progress. */
  async function followJob(jobId, noticeId, label) {
    updateMessage(noticeId, { jobId, label });
    for (;;) {
      await sleep(2000);
      let job;
      try {
        job = await readResponse(await fetch(`/api/jobs/${jobId}`));
      } catch (error) {
        updateMessage(noticeId, { status: 'error', text: `${label}: lost track of fact extraction. ${readableError(error)} If the backend was restarted, use "Extract facts" to finish the remaining chunks.` });
        return;
      }
      if (job.status === 'DONE') {
        const discarded = job.factsRejected ? `, ${plural(job.factsRejected, 'unsupported fact')} discarded` : '';
        const codes = job.codingEnabled ? ` ${plural(job.codesStored, 'medical code')} assigned.` : ' No code systems are loaded, so no medical codes were assigned.';
        updateMessage(noticeId, { status: 'success', text: `${label}: ${plural(job.factsStored, 'clinical fact')} extracted from ${plural(job.chunksTotal, 'chunk')}${discarded}.${codes}` });
        return;
      }
      if (job.status === 'FAILED') {
        updateMessage(noticeId, { status: 'error', text: `${label}: fact extraction and coding stopped after ${job.chunksDone}/${job.chunksTotal} chunks. ${job.error} Use "Extract facts" to retry.` });
        return;
      }
      const codes = job.codingEnabled ? `, ${plural(job.codesStored, 'code')}` : '';
      const progress = job.status === 'QUEUED' ? 'waiting for the model' : `${job.chunksDone}/${job.chunksTotal} chunks, ${plural(job.factsStored, 'fact')}${codes} so far`;
      updateMessage(noticeId, { text: `${label}: extracting clinical facts and codes (${progress})…` });
    }
  }

  /** Uploads one file at a time, so a file that fails is reported without stopping the others. */
  async function uploadDocuments(files) {
    setUploading(true);
    const extractions = [];
    for (const file of files) {
      extractions.push(...await uploadDocument(file));
    }
    setUploading(false);
    await Promise.all(extractions);
  }

  /** Returns the file's running extraction jobs, one per patient. */
  async function uploadDocument(file) {
    const noticeId = addMessage({ role: 'notice', status: 'loading', text: `Uploading ${file.name}…` });
    const formData = new FormData();
    formData.append('file', file);
    try {
      const result = await readResponse(await fetch('/api/documents', { method: 'POST', body: formData }));
      if (result.patientId !== patientId) setPatientId(result.patientId);
      const saved = result.patients.map((patient) => `MRN ${patient.patientId} (${plural(patient.chunksStored, 'chunk')})`).join(' and ');
      updateMessage(noticeId, { status: 'success', text: `${result.fileName} saved for ${saved}.` });
      // A file covering several patients is split per MRN; each part gets its own extraction job.
      return result.patients.map((patient) => {
        const label = `${result.fileName}, MRN ${patient.patientId}`;
        return followJob(patient.jobId, addMessage({ role: 'notice', status: 'loading', text: `${label}: extracting clinical facts…` }), label);
      });
    } catch (error) {
      updateMessage(noticeId, { status: 'error', text: `${file.name}: ${readableError(error)}` });
      return [];
    }
  }

  async function extractMissingFacts() {
    const noticeId = addMessage({ role: 'notice', status: 'loading', text: 'Looking for documents without extracted facts or codes…' });
    try {
      const result = await readResponse(await fetch(`/api/patients/${encodeURIComponent(patientId)}/extract-facts`, { method: 'POST' }));
      if (!result.jobId) {
        updateMessage(noticeId, { status: 'success', text: 'All documents already have extracted facts and codes.' });
        return;
      }
      await followJob(result.jobId, noticeId, `MRN ${patientId}`);
    } catch (error) {
      updateMessage(noticeId, { status: 'error', text: readableError(error) });
    }
  }

  async function askQuestion(question) {
    const history = messages.filter((message) => message.role === 'assistant' && !message.error)
      .map((message) => ({ question: message.question, answer: message.answer }));
    addMessage({ role: 'user', text: question });
    setThinking(true);
    try {
      const result = await readResponse(await fetch(`/api/patients/${encodeURIComponent(patientId)}/chat`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ question, history })
      }));
      addMessage({ role: 'assistant', question, ...result });
    } catch (error) {
      addMessage({ role: 'assistant', question, error: true, answer: readableError(error) });
    } finally {
      setThinking(false);
    }
  }

  return <div className="app">
    <TopBar patientId={patientId} onPatientChange={changePatient} onExtractFacts={extractMissingFacts} />
    <Thread messages={messages} thinking={thinking} patientId={patientId} onAsk={askQuestion} />
    <Composer patientId={patientId} thinking={thinking} uploading={uploading} onAsk={askQuestion} onUpload={uploadDocuments} />
  </div>;
}

function TopBar({ patientId, onPatientChange, onExtractFacts }) {
  const [draft, setDraft] = useState(patientId);
  useEffect(() => {
    setDraft(patientId);
  }, [patientId]);
  const next = draft.trim();

  return <header className="topbar">
    <div className="brand"><span className="brand-mark">P</span>Patient documents</div>
    <form className="patient-picker" onSubmit={(event) => { event.preventDefault(); if (next && next !== patientId) onPatientChange(next); }}>
      <label className="sr-only" htmlFor="patient-id">Patient MRN</label>
      <input id="patient-id" value={draft} onChange={(event) => setDraft(event.target.value)} placeholder="Patient MRN" pattern="[A-Za-z0-9_-]{1,64}" />
      {next && next !== patientId && <button type="submit">Open</button>}
      {patientId && next === patientId && <button type="button" className="ghost" onClick={onExtractFacts} title="Extract clinical facts and medical codes for documents that have none yet">Extract facts</button>}
    </form>
  </header>;
}

function Thread({ messages, thinking, patientId, onAsk }) {
  const end = useRef(null);
  useEffect(() => {
    end.current?.scrollIntoView({ behavior: 'smooth', block: 'end' });
  }, [messages, thinking]);

  return <main className="thread" aria-live="polite">
    {messages.length === 0 && <div className="empty">
      <h1>{patientId ? `Ask about MRN ${patientId}` : 'Upload a document or enter an MRN'}</h1>
      <p>{patientId ? 'Answers come only from this patient\'s documents and cite their sources.' : 'Use 📎 to upload a PDF or image with a labelled MRN, or type an MRN above.'}</p>
      {patientId && <div className="suggestions">{SUGGESTED_QUESTIONS.map((question) => <button key={question} type="button" onClick={() => onAsk(question)}>{question}</button>)}</div>}
    </div>}
    {messages.map((message) => {
      if (message.role === 'user') return <div key={message.id} className="bubble user">{message.text}</div>;
      if (message.role === 'notice') return <p key={message.id} className={`notice ${message.status}`}>{message.status === 'loading' && <span className="spinner" />}{message.text}</p>;
      return <AssistantMessage key={message.id} message={message} />;
    })}
    {thinking && <div className="bubble assistant thinking"><span /><span /><span /></div>}
    <div ref={end} />
  </main>;
}

function Composer({ patientId, thinking, uploading, onAsk, onUpload }) {
  const [draft, setDraft] = useState('');
  const fileInput = useRef(null);
  const canAsk = Boolean(patientId) && !thinking && draft.trim().length > 0;

  function send() {
    if (!canAsk) return;
    onAsk(draft.trim());
    setDraft('');
  }

  return <form className="composer" onSubmit={(event) => { event.preventDefault(); send(); }}>
    <button type="button" className="attach" disabled={uploading} onClick={() => fileInput.current?.click()} title="Upload PDFs or images" aria-label="Upload PDFs or images">📎</button>
    <input ref={fileInput} type="file" hidden multiple accept="application/pdf,image/png,image/jpeg"
      onChange={(event) => { const files = Array.from(event.target.files); event.target.value = ''; if (files.length > 0) onUpload(files); }} />
    <label className="sr-only" htmlFor="chat-input">Ask a question</label>
    <textarea id="chat-input" rows={1} value={draft} disabled={!patientId}
      placeholder={patientId ? 'Ask about medications, diagnoses, vitals, follow-ups…' : 'Upload a document or enter an MRN first'}
      onChange={(event) => setDraft(event.target.value)}
      onKeyDown={(event) => { if (event.key === 'Enter' && !event.shiftKey) { event.preventDefault(); send(); } }} />
    <button type="submit" className="send" disabled={!canAsk} aria-label="Send">↑</button>
  </form>;
}

function AssistantMessage({ message }) {
  if (message.error) return <div className="bubble assistant error">{message.answer}</div>;
  const rows = message.rows || [];
  return <div className="bubble assistant">
    <RichText text={message.answer} />
    {message.sources?.length > 0 && <div className="sources">{message.sources.map((source) => <span key={`${source.fileName}-${source.chunkNumber}`}>{source.fileName} · chunk {source.chunkNumber}</span>)}</div>}
    {message.sparql && <details>
      <summary>SPARQL</summary>
      <pre>{message.sparql}</pre>
    </details>}
    {rows.length > 0 && <details>
      <summary>{plural(rows.length, 'row')}</summary>
      <div className="table-wrap"><table>
        <thead><tr>{message.columns.map((column) => <th key={column}>{column}</th>)}</tr></thead>
        <tbody>{rows.map((row, index) => <tr key={index}>{message.columns.map((column) => <td key={column} title={row[column]}>{row[column]}</td>)}</tr>)}</tbody>
      </table></div>
    </details>}
  </div>;
}

/** Renders the small markdown subset the answer prompt allows: paragraphs, bullets, and **bold**. */
function RichText({ text }) {
  const blocks = [];
  for (const line of (text || '').split('\n')) {
    const bullet = line.match(/^\s*(?:[-*•]|\d+\.)\s+(.*)/);
    if (bullet) {
      const last = blocks[blocks.length - 1];
      if (last?.type === 'list') last.items.push(bullet[1]); else blocks.push({ type: 'list', items: [bullet[1]] });
    } else if (line.trim()) blocks.push({ type: 'p', text: line });
  }
  return <div className="rich-text">{blocks.map((block, index) => block.type === 'list'
    ? <ul key={index}>{block.items.map((item, itemIndex) => <li key={itemIndex}><Inline text={item} /></li>)}</ul>
    : <p key={index}><Inline text={block.text} /></p>)}</div>;
}

function Inline({ text }) {
  return text.split(/(\*\*[^*]+\*\*|\[[^\]]+, chunk \d+\])/g).map((part, index) => {
    if (part.startsWith('**') && part.endsWith('**')) return <strong key={index}>{part.slice(2, -2)}</strong>;
    if (/^\[[^\]]+, chunk \d+\]$/.test(part)) return <cite key={index}>{part.slice(1, -1)}</cite>;
    return part;
  });
}
