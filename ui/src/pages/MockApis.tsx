import { useEffect, useMemo, useRef, useState } from 'react';
import { Link } from 'react-router-dom';
import { api, errorText } from '../lib/api';
import { MOCK_URL } from '../lib/config';
import { recallSecret, hmacSha256Hex } from '../lib/hmac';
import { usePoll } from '../lib/hooks';
import { MOCK_MODES, MOCK_SERVICES, type Ledger, type MockBehaviour, type MockMode, type MockService } from '../lib/types';
import { CodeBlock, ErrorBanner, PageHeader } from '../components/Common';

const DEFAULT_BEHAVIOUR: MockBehaviour = { mode: 'OK', latencyMs: 0, failureRate: 0 };

const MODE_HINT: Record<MockMode, string> = {
  OK: 'Responds normally',
  SLOW: 'Adds the configured latency',
  TIMEOUT: 'Never responds within 30 s',
  ERROR_500: 'Always 500',
  ERROR_400: 'Always 400 (not retryable)',
  RATE_LIMIT: '429 with Retry-After: 2',
  FLAKY: '500 at the failure rate',
};

function ServiceCard({ service, current, onApplied }: { service: MockService; current?: MockBehaviour; onApplied: () => void }) {
  const [draft, setDraft] = useState<MockBehaviour>(current ?? DEFAULT_BEHAVIOUR);
  const [msg, setMsg] = useState<{ ok: boolean; text: string } | null>(null);
  const [busy, setBusy] = useState(false);
  const dirty = useRef(false);

  useEffect(() => {
    if (current && !dirty.current) setDraft(current);
  }, [current]);

  const edit = (patch: Partial<MockBehaviour>) => {
    dirty.current = true;
    setDraft((d) => ({ ...d, ...patch }));
  };

  const apply = async () => {
    setBusy(true);
    setMsg(null);
    try {
      await api.setBehaviour(service, draft);
      dirty.current = false;
      setMsg({ ok: true, text: 'Applied' });
      onApplied();
    } catch (e) {
      setMsg({ ok: false, text: errorText(e) });
    } finally {
      setBusy(false);
    }
  };

  const live = current?.mode ?? 'OK';
  return (
    <div className={`card svc-card ${live !== 'OK' ? 'svc-degraded' : ''}`}>
      <div className="svc-head">
        <h3>{service}</h3>
        <span className={`tag ${live === 'OK' ? 'tag-green' : 'tag-amber'}`}>{live}</span>
      </div>
      <label className="field">
        <span className="field-label">Mode</span>
        <select className="input" value={draft.mode} onChange={(e) => edit({ mode: e.target.value as MockMode })}>
          {MOCK_MODES.map((m) => (
            <option key={m} value={m}>
              {m}
            </option>
          ))}
        </select>
        <span className="small muted">{MODE_HINT[draft.mode]}</span>
      </label>
      <div className="form-row">
        <label className="field">
          <span className="field-label">Latency (ms)</span>
          <input
            className="input mono"
            type="number"
            min={0}
            step={50}
            value={draft.latencyMs}
            onChange={(e) => edit({ latencyMs: Math.max(0, Number(e.target.value) || 0) })}
          />
        </label>
        <label className="field">
          <span className="field-label">Failure rate (0–1)</span>
          <input
            className="input mono"
            type="number"
            min={0}
            max={1}
            step={0.05}
            value={draft.failureRate}
            onChange={(e) => edit({ failureRate: Math.min(1, Math.max(0, Number(e.target.value) || 0)) })}
          />
        </label>
      </div>
      <div className="svc-foot">
        <button type="button" className="btn btn-primary" disabled={busy} onClick={apply}>
          Apply
        </button>
        {msg && <span className={`small ${msg.ok ? 'ok-text' : 'err-text'}`}>{msg.text}</span>}
      </div>
    </div>
  );
}

const LEDGER_KEYS: (keyof Omit<Ledger, 'duplicatesPrevented'>)[] = [
  'charges',
  'refunds',
  'reservations',
  'releases',
  'shipments',
];

function doubleCharges(charges: unknown[]): string[] {
  const seen = new Map<string, number>();
  for (const c of charges) {
    const id = (c as { orderId?: unknown } | null)?.orderId;
    if (typeof id === 'string' || typeof id === 'number') seen.set(String(id), (seen.get(String(id)) ?? 0) + 1);
  }
  return [...seen].filter(([, n]) => n > 1).map(([id]) => id);
}

function LedgerPanel() {
  const { data, error, updatedAt, refresh } = usePoll(api.ledger, 2000);
  const [open, setOpen] = useState<string | null>(null);
  const doubles = useMemo(() => doubleCharges(data?.charges ?? []), [data]);

  const reset = async () => {
    if (!window.confirm('Clear the mock ledger, idempotency store and behaviours?')) return;
    try {
      await api.resetMock();
      refresh();
    } catch (e) {
      window.alert(errorText(e));
    }
  };

  return (
    <div className="card">
      <div className="svc-head">
        <h3>Ledger</h3>
        <span className="small muted">
          {updatedAt ? `updated ${new Date(updatedAt).toLocaleTimeString(undefined, { hour12: false })}` : ''} · every 2 s
        </span>
        <button type="button" className="btn btn-small btn-ghost-danger push-right" onClick={reset}>
          Reset mocks
        </button>
      </div>
      <ErrorBanner error={error} />
      <div className="tiles">
        {LEDGER_KEYS.map((k) => (
          <button
            key={k}
            type="button"
            className={`tile tile-button ${open === k ? 'active' : ''}`}
            onClick={() => setOpen(open === k ? null : k)}
          >
            <div className="tile-label">{k}</div>
            <div className="tile-value mono">{data?.[k]?.length ?? '—'}</div>
          </button>
        ))}
        <div className="tile">
          <div className="tile-label">duplicatesPrevented</div>
          <div className="tile-value mono">{data?.duplicatesPrevented ?? '—'}</div>
        </div>
        <div className={`tile ${doubles.length ? 'tile-bad' : 'tile-good'}`}>
          <div className="tile-label">double charges</div>
          <div className="tile-value mono">{data ? doubles.length : '—'}</div>
        </div>
      </div>
      {doubles.length > 0 && (
        <div className="banner banner-error small">
          Charged more than once: <span className="mono">{doubles.join(', ')}</span>
        </div>
      )}
      {open && data && (
        <div className="ledger-list">
          <div className="field-label">
            {open} (latest {Math.min(25, data[open as keyof Ledger] ? (data[open as keyof Ledger] as unknown[]).length : 0)})
          </div>
          <CodeBlock text={JSON.stringify((data[open as keyof Ledger] as unknown[]).slice(-25).reverse(), null, 2)} maxHeight={320} />
        </div>
      )}
    </div>
  );
}

interface SendResult {
  accepted: number;
  duplicates: number;
  rejected: number;
  firstError?: string;
  done: number;
  total: number;
}

function shuffle<T>(a: T[]): T[] {
  for (let i = a.length - 1; i > 0; i--) {
    const j = Math.floor(Math.random() * (i + 1));
    [a[i], a[j]] = [a[j], a[i]];
  }
  return a;
}

function TestOrders() {
  const workflows = usePoll(api.listWorkflows, 30000);
  const [workflowId, setWorkflowId] = useState('');
  const [secret, setSecret] = useState('');
  const [count, setCount] = useState(20);
  const [dupPct, setDupPct] = useState(10);
  const [concurrency, setConcurrency] = useState(5);
  const [result, setResult] = useState<SendResult | null>(null);
  const [running, setRunning] = useState(false);
  const stop = useRef(false);

  useEffect(() => {
    if (!workflowId && workflows.data?.length) {
      const preferred = workflows.data.find((w) => w.name === 'order-processing') ?? workflows.data[0];
      setWorkflowId(preferred.id);
    }
  }, [workflows.data, workflowId]);

  useEffect(() => {
    if (workflowId) setSecret(recallSecret(workflowId));
  }, [workflowId]);

  const send = async () => {
    const n = Math.max(1, Math.min(5000, Math.floor(count)));
    const dups = Math.min(n - 1, Math.round((n * Math.min(100, Math.max(0, dupPct))) / 100));
    const stamp = Date.now().toString(36);
    const uniques = Array.from({ length: n - dups }, (_, i) => ({
      orderId: `ord-${stamp}-${String(i + 1).padStart(4, '0')}`,
      amount: Math.round((10 + Math.random() * 190) * 100) / 100,
      email: `buyer${i + 1}@example.com`,
    }));
    const bodies = new Map(uniques.map((u) => [u.orderId, JSON.stringify(u)]));
    const queue = shuffle([
      ...uniques.map((u) => u.orderId),
      ...Array.from({ length: dups }, () => uniques[Math.floor(Math.random() * uniques.length)].orderId),
    ]);

    stop.current = false;
    setRunning(true);
    const r: SendResult = { accepted: 0, duplicates: 0, rejected: 0, done: 0, total: queue.length };
    setResult({ ...r });

    let next = 0;
    const worker = async () => {
      while (!stop.current && next < queue.length) {
        const body = bodies.get(queue[next++])!;
        try {
          const sig = await hmacSha256Hex(secret, body);
          const res = await api.postHook(workflowId, body, sig);
          if (res.status >= 200 && res.status < 300) {
            if (res.data.duplicate === true) r.duplicates++;
            else r.accepted++;
          } else {
            r.rejected++;
            r.firstError ??= `HTTP ${res.status} ${String(res.data.code ?? '')} ${String(res.data.message ?? '')}`.trim();
          }
        } catch (e) {
          r.rejected++;
          r.firstError ??= errorText(e);
        }
        r.done++;
        setResult({ ...r });
      }
    };
    await Promise.all(Array.from({ length: Math.max(1, Math.min(20, concurrency)) }, worker));
    setRunning(false);
  };

  const pct = result ? Math.round((result.done / Math.max(1, result.total)) * 100) : 0;

  return (
    <div className="card">
      <h3>Send test orders</h3>
      <p className="small muted">
        Signs each body with HMAC-SHA256 in the browser and posts it to <code className="mono">/hooks/&lt;workflowId&gt;</code>.
        Duplicates reuse an earlier orderId with the same body.
      </p>
      <div className="form-grid">
        <label className="field">
          <span className="field-label">Workflow</span>
          <select className="input" value={workflowId} onChange={(e) => setWorkflowId(e.target.value)}>
            {(workflows.data ?? []).map((w) => (
              <option key={w.id} value={w.id}>
                {w.name}
              </option>
            ))}
          </select>
        </label>
        <label className="field">
          <span className="field-label">Webhook secret</span>
          <input
            className="input mono"
            type="password"
            value={secret}
            onChange={(e) => setSecret(e.target.value)}
            placeholder="shown once when the workflow was created"
          />
        </label>
        <label className="field">
          <span className="field-label">Orders (N)</span>
          <input className="input mono" type="number" min={1} max={5000} value={count} onChange={(e) => setCount(Number(e.target.value))} />
        </label>
        <label className="field">
          <span className="field-label">% duplicates</span>
          <input className="input mono" type="number" min={0} max={100} value={dupPct} onChange={(e) => setDupPct(Number(e.target.value))} />
        </label>
        <label className="field">
          <span className="field-label">Concurrency</span>
          <input
            className="input mono"
            type="number"
            min={1}
            max={20}
            value={concurrency}
            onChange={(e) => setConcurrency(Number(e.target.value))}
          />
        </label>
      </div>
      <div className="svc-foot">
        {!running ? (
          <button type="button" className="btn btn-primary" disabled={!workflowId || !secret || count < 1} onClick={send}>
            Send {Math.max(0, Math.floor(count) || 0)} orders
          </button>
        ) : (
          <button type="button" className="btn" onClick={() => (stop.current = true)}>
            Stop
          </button>
        )}
        {workflowId && (
          <Link className="link small" to={`/executions?workflowId=${encodeURIComponent(workflowId)}`}>
            Watch executions →
          </Link>
        )}
      </div>
      {result && (
        <div className="send-result">
          <div className="progress">
            <div className="progress-bar" style={{ width: `${pct}%` }} />
          </div>
          <div className="mono small">
            {result.done}/{result.total} sent · <span className="ok-text">{result.accepted} accepted</span> ·{' '}
            <span>{result.duplicates} duplicate</span> · <span className={result.rejected ? 'err-text' : ''}>{result.rejected} rejected</span>
          </div>
          {result.firstError && <div className="small err-text">{result.firstError}</div>}
        </div>
      )}
    </div>
  );
}

export function MockApisPage() {
  const behaviour = usePoll(api.getBehaviour, 5000);
  return (
    <>
      <PageHeader title="Mock APIs" sub={<span className="mono">{MOCK_URL}</span>} />
      <ErrorBanner error={behaviour.error} onRetry={behaviour.refresh} />
      <div className="svc-grid">
        {MOCK_SERVICES.map((s) => (
          <ServiceCard key={s} service={s} current={behaviour.data?.[s]} onApplied={behaviour.refresh} />
        ))}
      </div>
      <div className="mock-bottom">
        <LedgerPanel />
        <TestOrders />
      </div>
    </>
  );
}
