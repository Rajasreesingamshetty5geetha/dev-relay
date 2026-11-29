import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { Link, useNavigate, useSearchParams } from 'react-router-dom';
import { api } from '../lib/api';
import { between, formatDuration, formatTime, parseTime, shortId } from '../lib/format';
import { useNow, usePoll } from '../lib/hooks';
import { useEventStream, type StreamMessage } from '../lib/sse';
import { EXECUTION_STATUSES, TERMINAL_STATUSES, type Execution, type ExecutionStatus } from '../lib/types';
import { StatusBadge } from '../components/StatusBadge';
import { Empty, ErrorBanner, LiveDot, PageHeader } from '../components/Common';

const PAGE = 50;

const sortNewest = (a: Execution, b: Execution) => (parseTime(b.startedAt) ?? 0) - (parseTime(a.startedAt) ?? 0);

function unwrapExecution(data: unknown): Execution | null {
  if (!data || typeof data !== 'object') return null;
  const o = data as Record<string, unknown>;
  const e = (o.execution ?? o) as Partial<Execution>;
  return typeof e.id === 'string' && typeof e.status === 'string' ? (e as Execution) : null;
}

export function ExecutionsPage() {
  const nav = useNavigate();
  const [params, setParams] = useSearchParams();
  const workflowId = params.get('workflowId') ?? '';
  const status = (params.get('status') ?? '') as ExecutionStatus | '';

  const workflows = usePoll(api.listWorkflows, 30000);
  const names = useMemo(() => new Map((workflows.data ?? []).map((w) => [w.id, w.name])), [workflows.data]);

  const [rows, setRows] = useState<Execution[]>([]);
  const [error, setError] = useState<unknown>(null);
  const [loading, setLoading] = useState(true);
  const [hasMore, setHasMore] = useState(false);
  const [reloadTick, setReloadTick] = useState(0);
  const reload = useCallback(() => setReloadTick((t) => t + 1), []);

  const filterKey = `${workflowId}|${status}`;
  const loadedKey = useRef('');

  useEffect(() => {
    let alive = true;
    setLoading(true);
    api
      .listExecutions({ workflowId, status, limit: PAGE })
      .then((list) => {
        if (!alive) return;
        if (loadedKey.current === filterKey) {
          // Same filters: merge the fresh first page so older pages stay loaded.
          setRows((prev) => {
            const fresh = new Map(list.map((r) => [r.id, r]));
            const kept = prev.map((r) => fresh.get(r.id) ?? r);
            const seen = new Set(prev.map((r) => r.id));
            return [...kept, ...list.filter((r) => !seen.has(r.id))].sort(sortNewest);
          });
        } else {
          loadedKey.current = filterKey;
          setRows([...list].sort(sortNewest));
          setHasMore(list.length >= PAGE);
        }
        setError(null);
      })
      .catch((e) => alive && setError(e))
      .finally(() => alive && setLoading(false));
    return () => {
      alive = false;
    };
  }, [workflowId, status, filterKey, reloadTick]);

  // Without a workflow there is no stream to follow, so refresh periodically instead.
  useEffect(() => {
    if (workflowId) return;
    const t = window.setInterval(reload, 5000);
    return () => window.clearInterval(t);
  }, [workflowId, reload]);

  const onMessage = useCallback(
    (m: StreamMessage) => {
      if (m.event !== 'execution.updated') return;
      const ex = unwrapExecution(m.data);
      if (!ex) return;
      setRows((prev) => {
        const idx = prev.findIndex((r) => r.id === ex.id);
        const matches = !status || ex.status === status;
        if (idx >= 0) {
          const next = [...prev];
          if (matches) next[idx] = { ...prev[idx], ...ex };
          else next.splice(idx, 1);
          return next;
        }
        return matches ? [ex, ...prev].sort(sortNewest) : prev;
      });
    },
    [status],
  );

  const stream = useEventStream(
    workflowId ? `/api/workflows/${encodeURIComponent(workflowId)}/stream` : null,
    onMessage,
    reload,
  );

  const loadMore = async () => {
    const last = rows[rows.length - 1];
    if (!last?.startedAt) return;
    try {
      const more = await api.listExecutions({ workflowId, status, limit: PAGE, before: last.startedAt });
      setRows((prev) => {
        const seen = new Set(prev.map((r) => r.id));
        return [...prev, ...more.filter((r) => !seen.has(r.id))].sort(sortNewest);
      });
      setHasMore(more.length >= PAGE);
    } catch (e) {
      setError(e);
    }
  };

  const anyRunning = rows.some((r) => !TERMINAL_STATUSES.includes(r.status));
  const now = useNow(1000, anyRunning);

  const setFilter = (key: string, value: string) => {
    const next = new URLSearchParams(params);
    if (value) next.set(key, value);
    else next.delete(key);
    setParams(next, { replace: true });
  };

  return (
    <>
      <PageHeader
        title="Executions"
        sub="Newest first"
        actions={
          <>
            <LiveDot state={stream} />
            <button type="button" className="btn" onClick={reload}>
              Refresh
            </button>
          </>
        }
      />
      <div className="filters">
        <label>
          <span className="field-label">Workflow</span>
          <select className="input" value={workflowId} onChange={(e) => setFilter('workflowId', e.target.value)}>
            <option value="">All workflows</option>
            {(workflows.data ?? []).map((w) => (
              <option key={w.id} value={w.id}>
                {w.name}
              </option>
            ))}
          </select>
        </label>
        <label>
          <span className="field-label">Status</span>
          <select className="input" value={status} onChange={(e) => setFilter('status', e.target.value)}>
            <option value="">Any status</option>
            {EXECUTION_STATUSES.map((s) => (
              <option key={s} value={s}>
                {s.replace(/_/g, ' ')}
              </option>
            ))}
          </select>
        </label>
        {!workflowId && <span className="small muted filters-hint">Pick a workflow for live updates.</span>}
      </div>
      <ErrorBanner error={error} onRetry={reload} />
      <div className="card card-flush">
        <table className="table">
          <thead>
            <tr>
              <th>Execution</th>
              <th>Workflow</th>
              <th>Trigger key</th>
              <th>Status</th>
              <th>Current step</th>
              <th>Started</th>
              <th className="num">Duration</th>
            </tr>
          </thead>
          <tbody>
            {rows.map((r) => (
              <tr key={r.id} className="row-link" onClick={() => nav(`/executions/${r.id}`)}>
                <td>
                  <Link className="mono link" to={`/executions/${r.id}`} onClick={(e) => e.stopPropagation()}>
                    {shortId(r.id)}
                  </Link>
                </td>
                <td>
                  {r.workflowName ?? names.get(r.workflowId) ?? <span className="mono">{shortId(r.workflowId)}</span>}
                  <span className="mono small muted"> v{r.version}</span>
                </td>
                <td className="mono small">{r.triggerKey ?? '—'}</td>
                <td>
                  <StatusBadge status={r.status} />
                </td>
                <td className="mono small">{r.currentStep ?? '—'}</td>
                <td className="mono small">{formatTime(r.startedAt)}</td>
                <td className="num mono small">{formatDuration(between(r.startedAt, r.finishedAt, now))}</td>
              </tr>
            ))}
          </tbody>
        </table>
        {!loading && rows.length === 0 && <Empty>No executions match these filters.</Empty>}
        {loading && rows.length === 0 && <Empty>Loading…</Empty>}
      </div>
      {hasMore && (
        <div className="center">
          <button type="button" className="btn" onClick={loadMore}>
            Load older
          </button>
        </div>
      )}
    </>
  );
}
