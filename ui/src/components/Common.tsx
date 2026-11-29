import { useState, type ReactNode } from 'react';
import { errorText } from '../lib/api';

export function CopyButton({ text, label = 'Copy' }: { text: string; label?: string }) {
  const [done, setDone] = useState(false);
  const copy = async () => {
    try {
      await navigator.clipboard.writeText(text);
    } catch {
      const ta = document.createElement('textarea');
      ta.value = text;
      document.body.appendChild(ta);
      ta.select();
      document.execCommand('copy');
      ta.remove();
    }
    setDone(true);
    window.setTimeout(() => setDone(false), 1500);
  };
  return (
    <button type="button" className="btn btn-small" onClick={copy}>
      {done ? 'Copied' : label}
    </button>
  );
}

export function CodeBlock({ text, copy = false, maxHeight }: { text: string; copy?: boolean; maxHeight?: number }) {
  return (
    <div className="codeblock">
      {copy && (
        <div className="codeblock-actions">
          <CopyButton text={text} />
        </div>
      )}
      <pre className="mono" style={maxHeight ? { maxHeight } : undefined}>
        {text || <span className="muted">(empty)</span>}
      </pre>
    </div>
  );
}

export function ErrorBanner({ error, onRetry }: { error: unknown; onRetry?: () => void }) {
  if (!error) return null;
  return (
    <div className="banner banner-error">
      <span>{errorText(error)}</span>
      {onRetry && (
        <button type="button" className="btn btn-small" onClick={onRetry}>
          Retry
        </button>
      )}
    </div>
  );
}

export function PageHeader({ title, sub, actions }: { title: ReactNode; sub?: ReactNode; actions?: ReactNode }) {
  return (
    <header className="page-header">
      <div>
        <h1>{title}</h1>
        {sub && <div className="page-sub">{sub}</div>}
      </div>
      {actions && <div className="page-actions">{actions}</div>}
    </header>
  );
}

export function LiveDot({ state }: { state: 'connecting' | 'open' | 'reconnecting' | 'off' }) {
  const label = { connecting: 'Connecting', open: 'Live', reconnecting: 'Reconnecting', off: 'Not live' }[state];
  return (
    <span className={`live live-${state}`} title={`Event stream: ${label}`}>
      <span className="live-dot" />
      {label}
    </span>
  );
}

export function Empty({ children }: { children: ReactNode }) {
  return <div className="empty">{children}</div>;
}
