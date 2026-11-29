export type ExecutionStatus =
  | 'PENDING'
  | 'RUNNING'
  | 'SUCCEEDED'
  | 'COMPENSATING'
  | 'FAILED'
  | 'NEEDS_ATTENTION'
  | 'CANCELLED';

export type StepStatus = 'WAITING' | 'RUNNING' | 'RETRY_SCHEDULED' | 'SUCCEEDED' | 'FAILED' | 'SKIPPED';

export type AnyStatus = ExecutionStatus | StepStatus;

export const EXECUTION_STATUSES: ExecutionStatus[] = [
  'PENDING',
  'RUNNING',
  'SUCCEEDED',
  'COMPENSATING',
  'FAILED',
  'NEEDS_ATTENTION',
  'CANCELLED',
];

export const TERMINAL_STATUSES: ExecutionStatus[] = ['SUCCEEDED', 'FAILED', 'CANCELLED'];

export interface WorkflowSummary {
  id: string;
  name: string;
  version?: number;
  currentVersion?: number;
  executionsToday?: number;
  lastStatus?: ExecutionStatus | null;
}

export interface WorkflowDetail {
  id: string;
  name?: string;
  definition: unknown;
  version?: number;
  currentVersion?: number;
  webhookUrl?: string;
}

export interface WorkflowCreated {
  id: string;
  name: string;
  version: number;
  webhookUrl: string;
  webhookSecret: string;
}

export interface Execution {
  id: string;
  workflowId: string;
  workflowName?: string;
  version: number;
  triggerKey?: string | null;
  input?: unknown;
  status: ExecutionStatus;
  currentStep?: string | null;
  error?: string | null;
  startedAt?: string | null;
  finishedAt?: string | null;
}

export type StepKind = 'FORWARD' | 'COMPENSATE';

export interface StepRun {
  id: string;
  executionId: string;
  stepId: string;
  stepIndex: number;
  kind: StepKind;
  status: StepStatus;
  attempt?: number;
  nextRunAt?: string | null;
  lockedUntil?: string | null;
  lockedBy?: string | null;
  output?: unknown;
  createdAt?: string;
  updatedAt?: string;
}

export interface AttemptRequest {
  method?: string;
  url?: string;
  headers?: Record<string, string | string[]>;
  body?: unknown;
}

export type AttemptOutcome = 'SUCCESS' | 'RETRYABLE' | 'FINAL' | 'UNKNOWN';

export interface Attempt {
  id: string;
  stepRunId: string;
  attemptNo: number;
  request?: AttemptRequest | null;
  responseStatus?: number | null;
  responseBody?: string | null;
  error?: string | null;
  outcome?: AttemptOutcome | null;
  durationMs?: number | null;
  startedAt?: string | null;
}

export interface StepWithAttempts {
  stepRun: StepRun;
  attempts: Attempt[];
}

export interface ExecutionEvent {
  id: number | string;
  executionId?: string;
  type: string;
  payload?: unknown;
  at?: string;
}

export interface ExecutionDetail {
  execution: Execution;
  steps: StepWithAttempts[];
  events: ExecutionEvent[];
}

export interface Stats {
  executionsByStatus: Partial<Record<ExecutionStatus, number>>;
  retryBacklog: number;
  openCircuits: string[];
}

export const MOCK_SERVICES = ['payments', 'inventory', 'shipping', 'email'] as const;
export type MockService = (typeof MOCK_SERVICES)[number];

export const MOCK_MODES = ['OK', 'SLOW', 'TIMEOUT', 'ERROR_500', 'ERROR_400', 'RATE_LIMIT', 'FLAKY'] as const;
export type MockMode = (typeof MOCK_MODES)[number];

export interface MockBehaviour {
  mode: MockMode;
  latencyMs: number;
  failureRate: number;
}

export interface Ledger {
  charges: unknown[];
  refunds: unknown[];
  reservations: unknown[];
  releases: unknown[];
  shipments: unknown[];
  duplicatesPrevented: number;
}
