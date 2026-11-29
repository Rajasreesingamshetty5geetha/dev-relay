import { Link } from 'react-router-dom';
import { api } from '../lib/api';
import { usePoll } from '../lib/hooks';
import { EXECUTION_STATUSES } from '../lib/types';
import { StatusBadge } from '../components/StatusBadge';
import { ErrorBanner, PageHeader } from '../components/Common';

export function StatsPage() {
  const { data, error, updatedAt, refresh } = usePoll(api.stats, 3000);
  const byStatus = data?.executionsByStatus ?? {};
  const extra = Object.keys(byStatus).filter((k) => !(EXECUTION_STATUSES as string[]).includes(k));
  const statuses = [...EXECUTION_STATUSES, ...extra] as string[];
  const counts = statuses.map((s) => Number((byStatus as Record<string, number>)[s] ?? 0));
  const total = counts.reduce((a, b) => a + b, 0);
  const max = Math.max(1, ...counts);
  const circuits = data?.openCircuits ?? [];

  return (
    <>
      <PageHeader
        title="Stats"
        sub={`Refreshed every 3 s${updatedAt ? ` · ${new Date(updatedAt).toLocaleTimeString(undefined, { hour12: false })}` : ''}`}
      />
      <ErrorBanner error={error} onRetry={refresh} />
      <div className="tiles tiles-wide">
        <div className="tile">
          <div className="tile-label">Executions</div>
          <div className="tile-value mono">{data ? total : '—'}</div>
        </div>
        <div className={`tile ${data && data.retryBacklog > 0 ? 'tile-info' : ''}`}>
          <div className="tile-label">Retry backlog</div>
          <div className="tile-value mono">{data?.retryBacklog ?? '—'}</div>
        </div>
        <div className={`tile ${circuits.length ? 'tile-bad' : data ? 'tile-good' : ''}`}>
          <div className="tile-label">Open circuits</div>
          <div className="tile-value mono">{data ? circuits.length : '—'}</div>
        </div>
      </div>
      <div className="stats-layout">
        <div className="card">
          <h3>Executions by status</h3>
          <div className="bars">
            {statuses.map((s, i) => (
              <Link key={s} className="bar-row" to={`/executions?status=${s}`}>
                <span className="bar-label">
                  <StatusBadge status={s} />
                </span>
                <span className="bar-track">
                  <span className={`bar-fill bar-${s.toLowerCase()}`} style={{ width: `${(counts[i] / max) * 100}%` }} />
                </span>
                <span className="bar-value mono">{counts[i]}</span>
              </Link>
            ))}
          </div>
        </div>
        <div className="card">
          <h3>Open circuits</h3>
          {circuits.length === 0 ? (
            <div className="small muted">All circuits closed.</div>
          ) : (
            <ul className="circuit-list">
              {circuits.map((h) => (
                <li key={h} className="mono">
                  <span className="circuit-dot" />
                  {h}
                </li>
              ))}
            </ul>
          )}
        </div>
      </div>
    </>
  );
}
