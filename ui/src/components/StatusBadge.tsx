import type { AnyStatus } from '../lib/types';

const TONE: Record<string, string> = {
  SUCCEEDED: 'green',
  SUCCESS: 'green',
  RUNNING: 'blue',
  RETRY_SCHEDULED: 'blue',
  RETRYABLE: 'blue',
  PENDING: 'slate',
  WAITING: 'slate',
  COMPENSATING: 'amber',
  FAILED: 'red',
  FINAL: 'red',
  NEEDS_ATTENTION: 'orange',
  UNKNOWN: 'orange',
  CANCELLED: 'grey',
  SKIPPED: 'grey',
};

const PULSE = new Set(['RUNNING', 'RETRY_SCHEDULED']);

export function StatusBadge({ status }: { status?: AnyStatus | string | null }) {
  if (!status) return <span className="muted">—</span>;
  const tone = TONE[status] ?? 'grey';
  return (
    <span className={`badge badge-${tone}${PULSE.has(status) ? ' badge-pulse' : ''}`}>
      <span className="badge-dot" />
      {status.replace(/_/g, ' ')}
    </span>
  );
}
