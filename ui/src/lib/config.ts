interface RuntimeConfig {
  apiUrl?: string;
  apiKey?: string;
  mockUrl?: string;
  /** Base URL the engine uses to reach the mock services (written into example definitions). */
  engineMockUrl?: string;
}

declare global {
  interface Window {
    __DEVRELAY_CONFIG__?: RuntimeConfig;
  }
}

const runtime: RuntimeConfig = (typeof window !== 'undefined' && window.__DEVRELAY_CONFIG__) || {};

const pick = (...values: (string | undefined)[]) => values.find((v) => v !== undefined && v !== null);
const trimSlash = (s: string) => s.replace(/\/+$/, '');

export const API_URL = trimSlash(pick(runtime.apiUrl, import.meta.env.VITE_API_URL) ?? 'http://localhost:8098');
export const API_KEY = pick(runtime.apiKey, import.meta.env.VITE_API_KEY) ?? 'dev-key-123';
export const MOCK_URL = trimSlash(pick(runtime.mockUrl, import.meta.env.VITE_MOCK_URL) ?? 'http://localhost:8099');
export const ENGINE_MOCK_URL = trimSlash(pick(runtime.engineMockUrl) ?? 'http://localhost:8099');
