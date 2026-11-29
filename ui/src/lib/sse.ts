import { useEffect, useRef, useState } from 'react';
import { API_KEY, API_URL } from './config';

export type StreamState = 'connecting' | 'open' | 'reconnecting' | 'off';

export interface StreamMessage {
  event: string;
  id: string;
  data: unknown;
}

const EVENTS = ['execution.updated', 'step.updated', 'attempt.recorded', 'heartbeat'];

/**
 * Subscribes to an engine SSE endpoint. The browser retries dropped connections on its
 * own (sending Last-Event-ID). When it gives up, the stream is reopened with backoff and
 * onReopen fires so the caller can refetch a snapshot and close any gap.
 */
export function useEventStream(
  path: string | null,
  onMessage: (m: StreamMessage) => void,
  onReopen?: () => void,
): StreamState {
  const [state, setState] = useState<StreamState>(path ? 'connecting' : 'off');
  const msgRef = useRef(onMessage);
  const reopenRef = useRef(onReopen);
  msgRef.current = onMessage;
  reopenRef.current = onReopen;

  useEffect(() => {
    if (!path) {
      setState('off');
      return;
    }
    let es: EventSource | null = null;
    let timer: number | undefined;
    let delay = 1000;
    let disposed = false;
    let everOpened = false;

    const handler = (ev: MessageEvent<string>) => {
      let data: unknown = ev.data;
      try {
        data = JSON.parse(ev.data);
      } catch {
        data = ev.data;
      }
      msgRef.current({ event: ev.type, id: ev.lastEventId, data });
    };

    const open = () => {
      if (disposed) return;
      const sep = path.includes('?') ? '&' : '?';
      const source = new EventSource(`${API_URL}${path}${sep}apiKey=${encodeURIComponent(API_KEY)}`);
      es = source;
      source.onopen = () => {
        setState('open');
        delay = 1000;
        if (everOpened) reopenRef.current?.();
        everOpened = true;
      };
      source.onerror = () => {
        setState('reconnecting');
        if (source.readyState === EventSource.CLOSED) {
          source.close();
          timer = window.setTimeout(open, delay);
          delay = Math.min(delay * 2, 15000);
        }
      };
      EVENTS.forEach((name) => source.addEventListener(name, handler as EventListener));
      source.onmessage = handler;
    };

    setState('connecting');
    open();
    return () => {
      disposed = true;
      window.clearTimeout(timer);
      es?.close();
    };
  }, [path]);

  return state;
}
