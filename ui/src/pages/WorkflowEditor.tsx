import { useEffect, useMemo, useRef, useState } from 'react';
import { Link, useLocation, useNavigate, useParams } from 'react-router-dom';
import { ApiError, api, errorText, versionOf } from '../lib/api';
import { API_URL } from '../lib/config';
import { ORDER_PROCESSING_EXAMPLE, SAMPLE_TRIGGER } from '../lib/example';
import { pretty } from '../lib/format';
import { rememberSecret } from '../lib/hmac';
import { JsonSyntaxError, fieldsInMessage, lineForField, parseJsonWithLines } from '../lib/jsonPositions';
import type { WorkflowCreated } from '../lib/types';
import { JsonEditor, type JsonEditorHandle, type LineMark } from '../components/JsonEditor';
import { CodeBlock, CopyButton, ErrorBanner, PageHeader } from '../components/Common';

interface ServerIssue {
  field?: string;
  message: string;
  line?: number;
}

const absolute = (url: string) => (url.startsWith('/') ? API_URL + url : url);

const shQuote = (s: string) => `'${s.replace(/'/g, `'\\''`)}'`;
const psQuote = (s: string) => `'${s.replace(/'/g, "''")}'`;

function bashCommand(url: string, secret: string, body: string) {
  return [
    `BODY=${shQuote(body)}`,
    `SECRET=${shQuote(secret)}`,
    `SIG=$(printf '%s' "$BODY" | openssl dgst -sha256 -hmac "$SECRET" | sed 's/^.* //')`,
    `curl -i -X POST ${shQuote(url)} \\`,
    `  -H 'Content-Type: application/json' \\`,
    `  -H "X-DevRelay-Signature: sha256=$SIG" \\`,
    `  --data-binary "$BODY"`,
  ].join('\n');
}

function powershellCommand(url: string, secret: string, body: string) {
  return [
    `$body = ${psQuote(body)}`,
    `$secret = ${psQuote(secret)}`,
    `$hmac = New-Object System.Security.Cryptography.HMACSHA256 (,[Text.Encoding]::UTF8.GetBytes($secret))`,
    `$sig = -join ($hmac.ComputeHash([Text.Encoding]::UTF8.GetBytes($body)) | ForEach-Object { $_.ToString('x2') })`,
    `Invoke-RestMethod -Method Post -Uri ${psQuote(url)} -ContentType 'application/json' \``,
    `  -Headers @{ 'X-DevRelay-Signature' = "sha256=$sig" } -Body ([Text.Encoding]::UTF8.GetBytes($body))`,
  ].join('\n');
}

function WebhookPanel({ url, secret }: { url: string; secret?: string }) {
  const [shell, setShell] = useState<'bash' | 'ps'>('bash');
  const body = JSON.stringify(SAMPLE_TRIGGER);
  const sec = secret ?? '<your webhook secret>';
  const cmd = shell === 'bash' ? bashCommand(url, sec, body) : powershellCommand(url, sec, body);
  return (
    <div className="card">
      <h3>Webhook</h3>
      <label className="field-label">URL</label>
      <div className="copy-row">
        <code className="mono copy-value">{url}</code>
        <CopyButton text={url} />
      </div>
      {secret && (
        <>
          <label className="field-label">Secret</label>
          <div className="copy-row">
            <code className="mono copy-value">{secret}</code>
            <CopyButton text={secret} />
          </div>
          <div className="banner banner-warn small">
            This secret is shown once. Copy it now. It is not shown again after you leave this page.
          </div>
        </>
      )}
      <div className="tabs">
        <button type="button" className={`tab${shell === 'bash' ? ' active' : ''}`} onClick={() => setShell('bash')}>
          bash
        </button>
        <button type="button" className={`tab${shell === 'ps' ? ' active' : ''}`} onClick={() => setShell('ps')}>
          PowerShell
        </button>
      </div>
      <CodeBlock text={cmd} copy />
    </div>
  );
}

function SecretCard() {
  const [name, setName] = useState('PAYMENT_KEY');
  const [value, setValue] = useState('');
  const [msg, setMsg] = useState<{ ok: boolean; text: string } | null>(null);
  const [busy, setBusy] = useState(false);
  const submit = async () => {
    setBusy(true);
    setMsg(null);
    try {
      await api.putSecret(name.trim(), value);
      setMsg({ ok: true, text: `Stored ${name.trim()}` });
      setValue('');
    } catch (e) {
      setMsg({ ok: false, text: errorText(e) });
    } finally {
      setBusy(false);
    }
  };
  return (
    <div className="card">
      <h3>Secrets</h3>
      <p className="small muted">
        Templates such as <code className="mono">{'{{secrets.PAYMENT_KEY}}'}</code> read from the secret store. Values
        are never returned by the API.
      </p>
      <div className="form-row">
        <input className="input mono" value={name} onChange={(e) => setName(e.target.value)} placeholder="NAME" />
        <input
          className="input mono"
          type="password"
          value={value}
          onChange={(e) => setValue(e.target.value)}
          placeholder="value"
        />
        <button type="button" className="btn" disabled={busy || !name.trim() || !value} onClick={submit}>
          Store
        </button>
      </div>
      {msg && <div className={`small ${msg.ok ? 'ok-text' : 'err-text'}`}>{msg.text}</div>}
    </div>
  );
}

export function WorkflowEditorPage() {
  const { id } = useParams();
  const isNew = !id;
  const nav = useNavigate();
  const location = useLocation();
  const editorRef = useRef<JsonEditorHandle>(null);

  const [text, setText] = useState(() => (isNew ? pretty(ORDER_PROCESSING_EXAMPLE) : ''));
  const [loadError, setLoadError] = useState<unknown>(null);
  const [loading, setLoading] = useState(!isNew);
  const [version, setVersion] = useState<number | undefined>();
  const [name, setName] = useState<string | undefined>();
  const [webhookUrl, setWebhookUrl] = useState<string | undefined>();
  const [created] = useState<WorkflowCreated | null>(
    () => (location.state as { created?: WorkflowCreated } | null)?.created ?? null,
  );
  const [saving, setSaving] = useState(false);
  const [serverError, setServerError] = useState<{ code: string; message: string; issues: ServerIssue[] } | null>(
    null,
  );
  const [savedNote, setSavedNote] = useState<string | null>(null);

  useEffect(() => {
    if ((location.state as { created?: unknown } | null)?.created) {
      nav(location.pathname, { replace: true, state: null });
    }
  }, [location.pathname, location.state, nav]);

  useEffect(() => {
    if (!id) return;
    let alive = true;
    setLoading(true);
    api
      .getWorkflow(id)
      .then((w) => {
        if (!alive) return;
        setText(pretty(w.definition));
        setVersion(versionOf(w));
        setName(w.name ?? (w.definition as { name?: string } | null)?.name);
        setWebhookUrl(w.webhookUrl);
        setLoadError(null);
      })
      .catch((e) => alive && setLoadError(e))
      .finally(() => alive && setLoading(false));
    return () => {
      alive = false;
    };
  }, [id]);

  const parsed = useMemo(() => {
    try {
      return { ok: true as const, ...parseJsonWithLines(text) };
    } catch (e) {
      if (e instanceof JsonSyntaxError) return { ok: false as const, error: e };
      return { ok: false as const, error: new JsonSyntaxError(String(e), 1, 1) };
    }
  }, [text]);

  const issues: ServerIssue[] = useMemo(() => {
    if (!serverError) return [];
    const lines = parsed.ok ? parsed.lines : new Map<string, number>();
    return serverError.issues.map((iss) => {
      const candidates = iss.field ? [iss.field] : fieldsInMessage(iss.message);
      let line: number | undefined;
      for (const c of candidates) {
        line = lineForField(lines, c);
        if (line) break;
      }
      return { ...iss, line };
    });
  }, [serverError, parsed]);

  const marks: LineMark[] = useMemo(() => {
    const m: LineMark[] = issues
      .filter((i) => i.line)
      .map((i) => ({ line: i.line!, kind: 'server', message: i.message }));
    if (!parsed.ok) m.push({ line: parsed.error.line, kind: 'syntax', message: parsed.error.message });
    return m;
  }, [issues, parsed]);

  const format = () => {
    if (parsed.ok) setText(JSON.stringify(parsed.value, null, 2));
  };

  const save = async () => {
    if (!parsed.ok) return;
    setSaving(true);
    setServerError(null);
    setSavedNote(null);
    try {
      if (isNew) {
        const res = await api.createWorkflow(parsed.value);
        rememberSecret(res.id, res.webhookSecret);
        nav(`/workflows/${res.id}`, { replace: true, state: { created: res } });
      } else {
        const res = await api.updateWorkflow(id, parsed.value);
        const v = versionOf(res ?? {}) ?? (version ?? 0) + 1;
        setVersion(v);
        if (res?.webhookUrl) setWebhookUrl(res.webhookUrl);
        setSavedNote(`Saved as version ${v}`);
      }
    } catch (e) {
      if (e instanceof ApiError) {
        const list: ServerIssue[] = e.fieldErrors.length ? e.fieldErrors : [{ message: e.message }];
        setServerError({ code: e.code, message: e.message, issues: list });
      } else {
        setServerError({ code: 'ERROR', message: errorText(e), issues: [{ message: errorText(e) }] });
      }
    } finally {
      setSaving(false);
    }
  };

  const hookUrl = created?.webhookUrl ?? webhookUrl ?? (id ? `${API_URL}/hooks/${id}` : undefined);

  return (
    <>
      <PageHeader
        title={isNew ? 'New workflow' : name ?? 'Workflow'}
        sub={
          isNew ? (
            'Prefilled with the order-processing example'
          ) : (
            <span className="mono">
              {id} · v{version ?? '?'}
            </span>
          )
        }
        actions={
          <>
            {!isNew && (
              <Link className="btn" to={`/executions?workflowId=${encodeURIComponent(id)}`}>
                Executions
              </Link>
            )}
            <button type="button" className="btn" onClick={format} disabled={!parsed.ok}>
              Format
            </button>
            <button type="button" className="btn btn-primary" onClick={save} disabled={!parsed.ok || saving || loading}>
              {saving ? 'Saving…' : isNew ? 'Create workflow' : 'Save new version'}
            </button>
          </>
        }
      />
      <ErrorBanner error={loadError} />
      <div className="editor-layout">
        <div className="editor-main">
          <div className={`validity ${parsed.ok ? 'validity-ok' : 'validity-bad'}`}>
            {parsed.ok ? (
              <>✓ Valid JSON</>
            ) : (
              <button type="button" className="linklike" onClick={() => editorRef.current?.jumpTo(parsed.error.line)}>
                ✕ Line {parsed.error.line}, column {parsed.error.column}: {parsed.error.message}
              </button>
            )}
            {savedNote && <span className="saved-note">{savedNote}</span>}
          </div>
          {loading ? (
            <div className="empty">Loading definition…</div>
          ) : (
            <JsonEditor ref={editorRef} value={text} onChange={setText} marks={marks} />
          )}
        </div>
        <div className="editor-side">
          {serverError && (
            <div className="card card-error">
              <h3>
                Server rejected the definition <span className="mono small">{serverError.code}</span>
              </h3>
              <ul className="issue-list">
                {issues.map((iss, i) => (
                  <li key={i}>
                    {iss.line ? (
                      <button type="button" className="linklike" onClick={() => editorRef.current?.jumpTo(iss.line!)}>
                        <span className="mono">line {iss.line}</span>
                      </button>
                    ) : null}
                    {iss.field && <span className="mono issue-field">{iss.field}</span>}
                    <span>{iss.message}</span>
                  </li>
                ))}
              </ul>
            </div>
          )}
          {hookUrl && !isNew && <WebhookPanel url={absolute(hookUrl)} secret={created?.webhookSecret} />}
          {isNew && (
            <div className="card">
              <h3>Before you save</h3>
              <p className="small muted">
                After the first save you get the webhook URL and its signing secret. The secret is shown only once.
              </p>
            </div>
          )}
          <SecretCard />
        </div>
      </div>
    </>
  );
}
