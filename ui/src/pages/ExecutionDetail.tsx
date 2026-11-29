import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { Link, useParams } from 'react-router-dom';
import { api, errorText, versionOf } from '../lib/api';
import { between, formatDuration, formatTime, maskHeader, parseTime, pretty, shortId } from '../lib/format';
import { useNow } from '../lib/hooks';
import { useEventStream, type StreamMessage } from '../lib/sse';
import {
  TERMINAL_STATUSES,
  type Attempt,
  type Execution,
  type ExecutionDetail,
  type ExecutionEvent,
  type StepRun,
  type StepWithAttempts,
} from '../lib/types';
import { StatusBadge } from '../components/StatusBadge';
import { CodeBlock, CopyButton, ErrorBanner, LiveDot, PageHeader } from '../components/Common';

type Detail = ExecutionDetail;

const obj = (v: unknown): Record<string, unknown> | null =>
  v && typeof v === 'object' && !Array.isArray(v) ? (v as Record<string, unknown>) : null;

function upsertAttempt(list: Attempt[], a: Attempt): Attempt[] {
  const i = list.findIndex((x) => x.id === a.id);
  const next = i >= 0 ? list.map((x, j) => (j === i ? { ...x, ...a } : x)) : [...list, a];
  return next.sort((x, y) => x.attemptNo - y.attemptNo);
}

function applyMessage(d: Detail, m: StreamMessage): { next: Detail; unknownStep: boolean } {
  const data = obj(m.data);
  let next = d;
  let unknownStep = false;
  if (data && m.event === 'execution.updated') {
    const ex = (obj(data.execution) ?? data) as Partial<Execution>;
    next = { ...d, execution: { ...d.execution, ...ex } };
  } else if (data && m.event === 'step.updated') {
    const sr = (obj(data.stepRun) ?? data) as unknown as StepRun;
    const attempts = Array.isArray(data.attempts) ? (data.attempts as Attempt[]) : null;
    if (sr?.id) {
      const i = d.steps.findIndex((s) => s.stepRun.id === sr.id);
      const steps = [...d.steps];
      if (i >= 0) {
        let merged = steps[i].attempts;
        if (attempts) attempts.forEach((a) => (merged = upsertAttempt(merged, a)));
        steps[i] = { stepRun: { ...steps[i].stepRun, ...sr }, attempts: merged };
      } else {
        steps.push({ stepRun: sr, attempts: attempts ?? [] });
      }
      next = { ...d, steps };
    }
  } else if (data && m.event === 'attempt.recorded') {
    const a = (obj(data.attempt) ?? data) as unknown as Attempt;
    if (a?.id) {
      const i = d.steps.findIndex((s) => s.stepRun.id === a.stepRunId);
      if (i >= 0) {
        const steps = [...d.steps];
        steps[i] = { ...steps[i], attempts: upsertAttempt(steps[i].attempts, a) };
        next = { ...d, steps };
      } else {
        unknownStep = true;
      }
    }
  }
  if (m.event !== 'heartbeat' && m.id && !d.events.some((e) => String(e.id) === m.id)) {
    const ev: ExecutionEvent = { id: m.id, type: m.event, at: new Date().toISOString(), payload: m.data };
    next = { ...next, events: [...next.events, ev] };
  }
  return { next, unknownStep };
}

function statusClass(code?: number | null) {
  if (!code) return 'http-none';
  if (code < 300) return 'http-2xx';
  if (code < 400) return 'http-3xx';
  if (code === 429) return 'http-429';
  if (code < 500) return 'http-4xx';
  return 'http-5xx';
}

function Headers({ headers }: { headers?: Record<string, string | string[]> }) {
  const entries = Object.entries(headers ?? {});
  if (!entries.length) return <div className="small muted">No headers</div>;
  return (
    <table className="kv mono small">
      <tbody>
        {entries.map(([k, v]) => (
          <tr key={k}>
            <th>{k}</th>
            <td>{maskHeader(k, Array.isArray(v) ? v.join(', ') : String(v))}</td>
          </tr>
        ))}
      </tbody>
    </table>
  );
}

function AttemptView({ a, prev }: { a: Attempt; prev?: Attempt }) {
  const gap = prev ? between(prev.startedAt, a.startedAt) : null;
  const req = a.request ?? {};
  return (
    <div className="attempt">
      <div className="attempt-head">
        <span className="mono strong">#{a.attemptNo}</span>
        <StatusBadge status={a.outcome ?? undefined} />
        <span className={`http mono ${statusClass(a.responseStatus)}`}>{a.responseStatus ?? 'no response'}</span>
        <span className="mono small muted">{formatTime(a.startedAt)}</span>
        <span className="mono small">{formatDuration(a.durationMs)}</span>
        {gap !== null && <span className="mono small muted">+{formatDuration(gap)} after #{prev!.attemptNo}</span>}
      </div>
      {a.error && <div className="attempt-error mono small">{a.error}</div>}
      <div className="attempt-grid">
        <section>
          <h4>Request</h4>
          <div className="req-line mono small">
            <span className="method">{req.method ?? '—'}</span>
            <span className="url">{req.url ?? '—'}</span>
          </div>
          <Headers headers={req.headers} />
          {req.body !== undefined && req.body !== null && <CodeBlock text={pretty(req.body)} maxHeight={220} />}
        </section>
        <section>
          <h4>
            Response <span className={`http mono ${statusClass(a.responseStatus)}`}>{a.responseStatus ?? '—'}</span>
          </h4>
          {a.responseBody ? (
            <CodeBlock text={pretty(a.responseBody)} maxHeight={260} />
          ) : (
            <div className="small muted">No body</div>
          )}
        </section>
      </div>
    </div>
  );
}

function Countdown({ at, now }: { at?: string | null; now: number }) {
  const t = parseTime(at);
  if (t === null) return null;
  const s = Math.ceil((t - now) / 1000);
  return <span className="countdown mono">{s > 0 ? `next retry in ${s} s` : 'retrying now…'}</span>;
}

interface TimelineItem {
  key: string;
  stepId: string;
  kind: 'FORWARD' | 'COMPENSATE';
  data?: StepWithAttempts;
}

function StepItem({
  item,
  open,
  onToggle,
  now,
}: {
  item: TimelineItem;
  open: boolean;
  onToggle: () => void;
  now: number;
}) {
  const sr = item.data?.stepRun;
  const attempts = item.data?.attempts ?? [];
  const status = sr?.status;
  const total = attempts.reduce((n, a) => n + (a.durationMs ?? 0), 0);
  return (
    <li className={`tl-item tl-${(status ?? 'pending').toLowerCase()} ${item.kind === 'COMPENSATE' ? 'tl-comp' : ''}`}>
      <span className="tl-node" />
      <div className="tl-body">
        <button type="button" className="tl-head" onClick={onToggle} disabled={!sr}>
          <span className="tl-caret">{sr ? (open ? '▾' : '▸') : ' '}</span>
          <span className="mono strong">{item.stepId}</span>
          {item.kind === 'COMPENSATE' && <span className="tag tag-amber">compensate</span>}
          {sr ? <StatusBadge status={status} /> : <span className="small muted">not started</span>}
          {status === 'RETRY_SCHEDULED' && <Countdown at={sr?.nextRunAt} now={now} />}
          <span className="tl-meta mono small muted">
            {attempts.length > 0 && `${attempts.length} attempt${attempts.length === 1 ? '' : 's'} · ${formatDuration(total)}`}
          </span>
        </button>
        {open && sr && (
          <div className="tl-detail">
            {attempts.length === 0 && <div className="small muted">No attempts recorded yet.</div>}
            {attempts.map((a, i) => (
              <AttemptView key={a.id} a={a} prev={attempts[i - 1]} />
            ))}
            {sr.output !== undefined && sr.output !== null && (
              <div className="step-output">
                <h4>Step output</h4>
                <CodeBlock text={pretty(sr.output)} maxHeight={220} />
              </div>
            )}
          </div>
        )}
      </div>
    </li>
  );
}

export function ExecutionDetailPage() {
  const { id = '' } = useParams();
  const [detail, setDetail] = useState<Detail | null>(null);
  const [error, setError] = useState<unknown>(null);
  const [wf, setWf] = useState<{ name?: string; version?: number; stepIds: string[] } | null>(null);
  const [toggles, setToggles] = useState<Record<string, boolean>>({});
  const [compensate, setCompensate] = useState(true);
  const [actionMsg, setActionMsg] = useState<{ ok: boolean; text: string } | null>(null);
  const [busy, setBusy] = useState(false);
  const [showEvents, setShowEvents] = useState(false);
  const pending = useRef<StreamMessage[]>([]);
  const current = useRef<Detail | null>(null);
  const refetchTimer = useRef<number | undefined>();

  const commit = (d: Detail | null) => {
    current.current = d;
    setDetail(d);
  };

  const load = useCallback(async () => {
    try {
      const d = await api.getExecution(id);
      let cur: Detail = { execution: d.execution, steps: d.steps ?? [], events: d.events ?? [] };
      for (const m of pending.current) cur = applyMessage(cur, m).next;
      pending.current = [];
      commit(cur);
      setError(null);
    } catch (e) {
      setError(e);
    }
  }, [id]);

  useEffect(() => {
    pending.current = [];
    commit(null);
    void load();
    return () => window.clearTimeout(refetchTimer.current);
  }, [load]);

  const workflowId = detail?.execution.workflowId;
  useEffect(() => {
    if (!workflowId) return;
    let alive = true;
    api
      .getWorkflow(workflowId)
      .then((w) => {
        if (!alive) return;
        const def = obj(w.definition) ?? obj(typeof w.definition === 'string' ? JSON.parse(w.definition) : null);
        const steps = Array.isArray(def?.steps) ? (def!.steps as { id?: string }[]) : [];
        setWf({
          name: w.name ?? (typeof def?.name === 'string' ? def.name : undefined),
          version: versionOf(w),
          stepIds: steps.map((s) => s.id).filter((s): s is string => typeof s === 'string'),
        });
      })
      .catch(() => alive && setWf(null));
    return () => {
      alive = false;
    };
  }, [workflowId]);

  const onMessage = useCallback(
    (m: StreamMessage) => {
      const d = current.current;
      if (!d) {
        pending.current.push(m);
        return;
      }
      const r = applyMessage(d, m);
      if (r.next !== d) commit(r.next);
      if (r.unknownStep) {
        window.clearTimeout(refetchTimer.current);
        refetchTimer.current = window.setTimeout(() => void load(), 300);
      }
    },
    [load],
  );

  const stream = useEventStream(id ? `/api/executions/${encodeURIComponent(id)}/stream` : null, onMessage, load);

  const timeline = useMemo(() => {
    if (!detail) return { forward: [] as TimelineItem[], comp: [] as TimelineItem[] };
    const fw = detail.steps
      .filter((s) => s.stepRun.kind !== 'COMPENSATE')
      .sort((a, b) => a.stepRun.stepIndex - b.stepRun.stepIndex);
    const forward: TimelineItem[] = fw.map((s) => ({
      key: s.stepRun.id,
      stepId: s.stepRun.stepId,
      kind: 'FORWARD',
      data: s,
    }));
    if (wf && wf.version === detail.execution.version) {
      const have = new Set(fw.map((s) => s.stepRun.stepId));
      wf.stepIds.forEach((sid, idx) => {
        if (!have.has(sid)) forward.splice(Math.min(idx, forward.length), 0, { key: `pending-${sid}`, stepId: sid, kind: 'FORWARD' });
      });
    }
    const comp: TimelineItem[] = detail.steps
      .filter((s) => s.stepRun.kind === 'COMPENSATE')
      .sort(
        (a, b) =>
          (parseTime(a.stepRun.createdAt) ?? 0) - (parseTime(b.stepRun.createdAt) ?? 0) ||
          b.stepRun.stepIndex - a.stepRun.stepIndex,
      )
      .map((s) => ({ key: s.stepRun.id, stepId: s.stepRun.stepId, kind: 'COMPENSATE', data: s }));
    return { forward, comp };
  }, [detail, wf]);

  const ex = detail?.execution;
  const terminal = ex ? TERMINAL_STATUSES.includes(ex.status) : true;
  const anyRetry = detail?.steps.some((s) => s.stepRun.status === 'RETRY_SCHEDULED') ?? false;
  const now = useNow(250, anyRetry || !terminal);

  const isOpen = (item: TimelineItem) => {
    if (item.key in toggles) return toggles[item.key];
    const st = item.data?.stepRun.status;
    return st === 'FAILED' || st === 'RETRY_SCHEDULED' || st === 'RUNNING';
  };

  const run = async (fn: () => Promise<unknown>, okText: string) => {
    setBusy(true);
    setActionMsg(null);
    try {
      await fn();
      setActionMsg({ ok: true, text: okText });
      void load();
    } catch (e) {
      setActionMsg({ ok: false, text: errorText(e) });
    } finally {
      setBusy(false);
    }
  };

  const canReplay = ex?.status === 'FAILED' || ex?.status === 'NEEDS_ATTENTION';
  const canCancel = ex && !terminal && ex.status !== 'COMPENSATING';

  return (
    <>
      <PageHeader
        title={
          <span className="title-row">
            Execution <span className="mono title-id">{shortId(id)}</span>
            {ex && <StatusBadge status={ex.status} />}
          </span>
        }
        sub={
          <span className="mono small">
            {id} <CopyButton text={id} label="Copy id" />
          </span>
        }
        actions={
          <>
            <LiveDot state={stream} />
            {canReplay && (
              <button
                type="button"
                className="btn btn-primary"
                disabled={busy}
                onClick={() => run(() => api.replay(id), 'Replay started')}
              >
                Replay
              </button>
            )}
            {canCancel && (
              <span className="cancel-group">
                <label className="check small">
                  <input type="checkbox" checked={compensate} onChange={(e) => setCompensate(e.target.checked)} />
                  compensate
                </label>
                <button
                  type="button"
                  className="btn btn-danger"
                  disabled={busy}
                  onClick={() => {
                    if (window.confirm(`Cancel this execution${compensate ? ' and run compensation' : ''}?`)) {
                      void run(() => api.cancel(id, compensate), 'Cancel requested');
                    }
                  }}
                >
                  Cancel
                </button>
              </span>
            )}
          </>
        }
      />
      <ErrorBanner error={error} onRetry={load} />
      {actionMsg && <div className={`banner ${actionMsg.ok ? 'banner-ok' : 'banner-error'}`}>{actionMsg.text}</div>}

      {ex && (
        <div className="card meta-grid">
          <div>
            <div className="field-label">Workflow</div>
            <Link className="link" to={`/workflows/${ex.workflowId}`}>
              {ex.workflowName ?? wf?.name ?? shortId(ex.workflowId)}
            </Link>
          </div>
          <div>
            <div className="field-label">Version</div>
            <div className="mono">v{ex.version}</div>
          </div>
          <div>
            <div className="field-label">Trigger key</div>
            <div className="mono">{ex.triggerKey ?? '—'}</div>
          </div>
          <div>
            <div className="field-label">Current step</div>
            <div className="mono">{ex.currentStep ?? '—'}</div>
          </div>
          <div>
            <div className="field-label">Started</div>
            <div className="mono">{formatTime(ex.startedAt)}</div>
          </div>
          <div>
            <div className="field-label">Finished</div>
            <div className="mono">{formatTime(ex.finishedAt)}</div>
          </div>
          <div>
            <div className="field-label">Duration</div>
            <div className="mono">{formatDuration(between(ex.startedAt, ex.finishedAt, now))}</div>
          </div>
          {ex.error && (
            <div className="meta-error">
              <div className="field-label">Error</div>
              <div className="mono small err-text">{ex.error}</div>
            </div>
          )}
        </div>
      )}

      {detail && (
        <div className="detail-layout">
          <div className="card">
            <h3>Steps</h3>
            <ol className="timeline">
              {timeline.forward.map((it) => (
                <StepItem
                  key={it.key}
                  item={it}
                  now={now}
                  open={isOpen(it)}
                  onToggle={() => setToggles((t) => ({ ...t, [it.key]: !isOpen(it) }))}
                />
              ))}
            </ol>
            {timeline.comp.length > 0 && (
              <>
                <div className="tl-divider">Compensation</div>
                <ol className="timeline">
                  {timeline.comp.map((it) => (
                    <StepItem
                      key={it.key}
                      item={it}
                      now={now}
                      open={isOpen(it)}
                      onToggle={() => setToggles((t) => ({ ...t, [it.key]: !isOpen(it) }))}
                    />
                  ))}
                </ol>
              </>
            )}
            {timeline.forward.length === 0 && <div className="small muted">No steps yet.</div>}
          </div>
          <div className="detail-side">
            <div className="card">
              <h3>Trigger input</h3>
              <CodeBlock text={pretty(ex?.input) || '(none)'} copy maxHeight={320} />
            </div>
            <div className="card">
              <button type="button" className="tl-head" onClick={() => setShowEvents((v) => !v)}>
                <span className="tl-caret">{showEvents ? '▾' : '▸'}</span>
                <h3 className="inline">Events</h3>
                <span className="small muted">{detail.events.length}</span>
              </button>
              {showEvents && (
                <ul className="events mono small">
                  {[...detail.events].reverse().map((e) => (
                    <li key={String(e.id)}>
                      <span className="muted">#{e.id}</span> <span className="strong">{e.type}</span>{' '}
                      <span className="muted">{formatTime(e.at)}</span>
                    </li>
                  ))}
                </ul>
              )}
            </div>
          </div>
        </div>
      )}
      {!detail && !error && <div className="empty">Loading execution…</div>}
    </>
  );
}
