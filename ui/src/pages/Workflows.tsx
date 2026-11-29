import { Link, useNavigate } from 'react-router-dom';
import { api, versionOf } from '../lib/api';
import { usePoll } from '../lib/hooks';
import { StatusBadge } from '../components/StatusBadge';
import { Empty, ErrorBanner, PageHeader } from '../components/Common';

export function WorkflowsPage() {
  const nav = useNavigate();
  const { data, error, refresh } = usePoll(api.listWorkflows, 5000);

  return (
    <>
      <PageHeader
        title="Workflows"
        sub="Versioned webhook workflows"
        actions={
          <button type="button" className="btn btn-primary" onClick={() => nav('/workflows/new')}>
            New workflow
          </button>
        }
      />
      <ErrorBanner error={error} onRetry={refresh} />
      <div className="card card-flush">
        <table className="table">
          <thead>
            <tr>
              <th>Name</th>
              <th className="num">Version</th>
              <th className="num">Executions today</th>
              <th>Last status</th>
              <th />
            </tr>
          </thead>
          <tbody>
            {data?.map((w) => (
              <tr key={w.id} className="row-link" onClick={() => nav(`/workflows/${w.id}`)}>
                <td>
                  <div className="strong">{w.name}</div>
                  <div className="mono small muted">{w.id}</div>
                </td>
                <td className="num mono">v{versionOf(w) ?? '?'}</td>
                <td className="num mono">{w.executionsToday ?? 0}</td>
                <td>
                  <StatusBadge status={w.lastStatus} />
                </td>
                <td className="right" onClick={(e) => e.stopPropagation()}>
                  <Link className="link" to={`/executions?workflowId=${encodeURIComponent(w.id)}`}>
                    Executions →
                  </Link>
                </td>
              </tr>
            ))}
          </tbody>
        </table>
        {data && data.length === 0 && (
          <Empty>
            No workflows yet. <Link to="/workflows/new">Create one</Link> from the order-processing example.
          </Empty>
        )}
        {!data && !error && <Empty>Loading…</Empty>}
      </div>
    </>
  );
}
