export function parseTime(s?: string | null): number | null {
  if (!s) return null;
  const t = Date.parse(s);
  return Number.isNaN(t) ? null : t;
}

export function formatTime(s?: string | null): string {
  const t = parseTime(s);
  if (t === null) return '—';
  const d = new Date(t);
  const sameDay = d.toDateString() === new Date().toDateString();
  const time = d.toLocaleTimeString(undefined, { hour12: false }) + '.' + String(d.getMilliseconds()).padStart(3, '0');
  return sameDay ? time : `${d.toLocaleDateString()} ${time}`;
}

export function formatDuration(ms: number | null | undefined): string {
  if (ms === null || ms === undefined || Number.isNaN(ms)) return '—';
  if (ms < 1000) return `${Math.max(0, Math.round(ms))} ms`;
  const s = ms / 1000;
  if (s < 60) return `${s.toFixed(s < 10 ? 2 : 1)} s`;
  const m = Math.floor(s / 60);
  const rem = Math.round(s % 60);
  if (m < 60) return `${m}m ${rem}s`;
  return `${Math.floor(m / 60)}h ${m % 60}m`;
}

export function between(start?: string | null, end?: string | null, now = Date.now()): number | null {
  const a = parseTime(start);
  if (a === null) return null;
  const b = parseTime(end) ?? now;
  return b - a;
}

export const shortId = (id?: string | null) => (id ? id.slice(0, 8) : '—');

export function pretty(v: unknown): string {
  if (v === undefined || v === null) return '';
  if (typeof v === 'string') {
    try {
      return JSON.stringify(JSON.parse(v), null, 2);
    } catch {
      return v;
    }
  }
  return JSON.stringify(v, null, 2);
}

const SENSITIVE = /authorization|api[-_]?key|secret|token|password|cookie|signature/i;

export function maskHeader(name: string, value: string): string {
  if (!SENSITIVE.test(name)) return value;
  if (/\*{3}|•|masked|redacted/i.test(value)) return value;
  const space = value.indexOf(' ');
  if (space > 0 && space < 12) return `${value.slice(0, space)} ••••••`;
  return '••••••';
}
