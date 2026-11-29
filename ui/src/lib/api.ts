import { API_KEY, API_URL, MOCK_URL } from './config';
import type {
  Execution,
  ExecutionDetail,
  ExecutionStatus,
  Ledger,
  MockBehaviour,
  MockMode,
  MockService,
  Stats,
  WorkflowCreated,
  WorkflowDetail,
  WorkflowSummary,
} from './types';
import { MOCK_SERVICES } from './types';

export interface FieldError {
  field?: string;
  message: string;
}

export class ApiError extends Error {
  readonly status: number;
  readonly code: string;
  readonly fieldErrors: FieldError[];

  constructor(status: number, code: string, message: string, fieldErrors: FieldError[] = []) {
    super(message);
    this.status = status;
    this.code = code;
    this.fieldErrors = fieldErrors;
  }
}

function asFieldErrors(raw: unknown): FieldError[] {
  if (!Array.isArray(raw)) return [];
  return raw
    .map((e): FieldError | null => {
      if (typeof e === 'string') return { message: e };
      if (e && typeof e === 'object') {
        const o = e as Record<string, unknown>;
        const message = String(o.message ?? o.defaultMessage ?? o.error ?? '');
        const field = o.field ?? o.path ?? o.pointer;
        return { field: typeof field === 'string' ? field : undefined, message };
      }
      return null;
    })
    .filter((e): e is FieldError => e !== null && e.message !== '');
}

async function request<T>(base: string, path: string, init: RequestInit = {}, withKey = true): Promise<T> {
  const headers = new Headers(init.headers);
  if (init.body !== undefined && !headers.has('Content-Type')) headers.set('Content-Type', 'application/json');
  if (withKey) headers.set('X-Api-Key', API_KEY);
  let res: Response;
  try {
    res = await fetch(base + path, { ...init, headers });
  } catch (e) {
    throw new ApiError(0, 'NETWORK', `Cannot reach ${base} (${e instanceof Error ? e.message : String(e)})`);
  }
  const text = await res.text();
  let data: unknown = undefined;
  if (text) {
    try {
      data = JSON.parse(text);
    } catch {
      data = text;
    }
  }
  if (!res.ok) {
    const o = data && typeof data === 'object' ? (data as Record<string, unknown>) : {};
    throw new ApiError(
      res.status,
      typeof o.code === 'string' ? o.code : `HTTP_${res.status}`,
      typeof o.message === 'string' ? o.message : typeof data === 'string' && data ? data : res.statusText,
      asFieldErrors(o.errors ?? o.fieldErrors ?? o.details),
    );
  }
  return data as T;
}

const engine = <T>(path: string, init?: RequestInit) => request<T>(API_URL, path, init);
const mock = <T>(path: string, init?: RequestInit) => request<T>(MOCK_URL, path, init, false);

function asList<T>(data: unknown): T[] {
  if (Array.isArray(data)) return data as T[];
  if (data && typeof data === 'object') {
    const o = data as Record<string, unknown>;
    for (const k of ['items', 'content', 'executions', 'workflows', 'data']) {
      if (Array.isArray(o[k])) return o[k] as T[];
    }
  }
  return [];
}

export const versionOf = (w: { version?: number; currentVersion?: number }) => w.version ?? w.currentVersion;

export interface ExecutionQuery {
  workflowId?: string;
  status?: ExecutionStatus | '';
  limit?: number;
  before?: string;
}

export interface HookResult {
  status: number;
  data: Record<string, unknown>;
}

export const api = {
  listWorkflows: async () => asList<WorkflowSummary>(await engine<unknown>('/api/workflows')),
  getWorkflow: (id: string) => engine<WorkflowDetail>(`/api/workflows/${encodeURIComponent(id)}`),
  createWorkflow: (definition: unknown) =>
    engine<WorkflowCreated>('/api/workflows', { method: 'POST', body: JSON.stringify({ definition }) }),
  updateWorkflow: (id: string, definition: unknown) =>
    engine<WorkflowDetail>(`/api/workflows/${encodeURIComponent(id)}`, {
      method: 'PUT',
      body: JSON.stringify({ definition }),
    }),

  listExecutions: async (q: ExecutionQuery) => {
    const p = new URLSearchParams();
    if (q.workflowId) p.set('workflowId', q.workflowId);
    if (q.status) p.set('status', q.status);
    if (q.limit) p.set('limit', String(q.limit));
    if (q.before) p.set('before', q.before);
    const qs = p.toString();
    return asList<Execution>(await engine<unknown>(`/api/executions${qs ? `?${qs}` : ''}`));
  },
  getExecution: (id: string) => engine<ExecutionDetail>(`/api/executions/${encodeURIComponent(id)}`),
  replay: (id: string) => engine<unknown>(`/api/executions/${encodeURIComponent(id)}/replay`, { method: 'POST' }),
  cancel: (id: string, compensate: boolean) =>
    engine<unknown>(`/api/executions/${encodeURIComponent(id)}/cancel`, {
      method: 'POST',
      body: JSON.stringify({ compensate }),
    }),

  stats: () => engine<Stats>('/api/stats'),
  putSecret: (name: string, value: string) =>
    engine<unknown>('/api/secrets', { method: 'POST', body: JSON.stringify({ name, value }) }),

  postHook: async (workflowId: string, rawBody: string, signature: string): Promise<HookResult> => {
    const res = await fetch(`${API_URL}/hooks/${encodeURIComponent(workflowId)}`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', 'X-DevRelay-Signature': `sha256=${signature}` },
      body: rawBody,
    });
    let data: Record<string, unknown> = {};
    try {
      data = (await res.json()) as Record<string, unknown>;
    } catch {
      data = {};
    }
    return { status: res.status, data };
  },

  getBehaviour: async (): Promise<Partial<Record<MockService, MockBehaviour>>> => {
    const raw = await mock<unknown>('/admin/behaviour');
    const out: Partial<Record<MockService, MockBehaviour>> = {};
    const put = (svc: unknown, v: unknown) => {
      if (typeof svc !== 'string' || !(MOCK_SERVICES as readonly string[]).includes(svc)) return;
      const o = (v && typeof v === 'object' ? v : {}) as Record<string, unknown>;
      out[svc as MockService] = {
        mode: (typeof o.mode === 'string' ? o.mode : 'OK') as MockMode,
        latencyMs: Number(o.latencyMs ?? 0) || 0,
        failureRate: Number(o.failureRate ?? 0) || 0,
      };
    };
    if (Array.isArray(raw)) raw.forEach((v) => put((v as Record<string, unknown> | null)?.service, v));
    else if (raw && typeof raw === 'object') Object.entries(raw).forEach(([k, v]) => put(k, v));
    return out;
  },
  setBehaviour: (service: MockService, b: MockBehaviour) =>
    mock<unknown>('/admin/behaviour', { method: 'POST', body: JSON.stringify({ service, ...b }) }),
  ledger: () => mock<Ledger>('/admin/ledger'),
  resetMock: () => mock<unknown>('/admin/reset', { method: 'POST' }),
};

export const errorText = (e: unknown) =>
  e instanceof ApiError ? `${e.code}: ${e.message}` : e instanceof Error ? e.message : String(e);
