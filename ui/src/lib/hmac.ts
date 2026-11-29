const enc = new TextEncoder();

export async function hmacSha256Hex(secret: string, body: string): Promise<string> {
  const key = await crypto.subtle.importKey('raw', enc.encode(secret), { name: 'HMAC', hash: 'SHA-256' }, false, [
    'sign',
  ]);
  const sig = await crypto.subtle.sign('HMAC', key, enc.encode(body));
  return Array.from(new Uint8Array(sig), (b) => b.toString(16).padStart(2, '0')).join('');
}

const SECRET_PREFIX = 'devrelay.secret.';

export const rememberSecret = (workflowId: string, secret: string) =>
  sessionStorage.setItem(SECRET_PREFIX + workflowId, secret);

export const recallSecret = (workflowId: string) => sessionStorage.getItem(SECRET_PREFIX + workflowId) ?? '';
