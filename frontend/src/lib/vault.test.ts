import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

const nativeVault = vi.hoisted(() => ({ stored: '', failRead: false, failWrite: false }));
vi.mock('@tauri-apps/api/core', () => ({
  Channel: class {
    onmessage = (_: unknown) => {};
  },
  invoke: async (cmd: string, args?: { data?: string }) => {
    if (cmd === 'plugin:ultronbrain|vaultget') {
      if (nativeVault.failRead) throw new Error('KeyStoreException');
      return { data: nativeVault.stored };
    }
    if (cmd === 'plugin:ultronbrain|vaultset') {
      if (nativeVault.failWrite) throw new Error('KeyStoreException');
      nativeVault.stored = args?.data ?? '';
    }
    return undefined;
  },
}));

import { authHeaders } from './api';
import { copyPcKeys, pcKeys } from './brain';
import { checkLink, loadLink, saveLink } from './phone';
import { getPhonePairKey, hydrateVault, resetVaultCache, useVault } from './vault';

const NV = `nvapi-${'a'.repeat(40)}`;
const CL = `sk-ant-api03-${'e'.repeat(40)}`;

beforeEach(() => {
  nativeVault.stored = '';
  nativeVault.failRead = false;
  nativeVault.failWrite = false;
  resetVaultCache();
  const kept = new Map<string, string>();
  vi.stubGlobal('localStorage', {
    getItem: (k: string) => kept.get(k) ?? null,
    setItem: (k: string, v: string) => kept.set(k, v),
    removeItem: (k: string) => kept.delete(k),
  });
  vi.stubGlobal('window', { __TAURI_INTERNALS__: {} });
  vi.stubGlobal('navigator', { userAgent: 'Mozilla/5.0 (Linux; Android 14)' });
});

afterEach(() => vi.unstubAllGlobals());

describe('Android Keystore vault', () => {
  it('keeps pairing and AI keys out of localStorage and exposes them in memory', async () => {
    saveLink({ ...loadLink(), address: 'https://my-pc.tail1.ts.net', key: 'pair-secret-123456', nvidia: NV, claude: CL });
    await new Promise((r) => setTimeout(r, 0));

    const rawLink = localStorage.getItem('ultron.phone') || '';
    expect(rawLink).not.toContain('pair-secret-123456');
    expect(rawLink).not.toContain(NV);
    expect(rawLink).not.toContain(CL);
    expect(JSON.parse(rawLink).address).toBe('https://my-pc.tail1.ts.net');

    expect(nativeVault.stored).toContain('pair-secret-123456');
    expect(nativeVault.stored).toContain(NV);
    expect(loadLink().key).toBe('pair-secret-123456');
    expect(loadLink().nvidia).toBe(NV);
    expect(getPhonePairKey()).toBe('pair-secret-123456');
    expect(authHeaders()['X-Roohu-Phone']).toBe('pair-secret-123456');
  });

  it('fails closed when Android Keystore cannot be opened', async () => {
    nativeVault.failRead = true;
    localStorage.setItem('ultron.phone', JSON.stringify({
      address: 'https://my-pc.tail1.ts.net',
      key: 'legacy-pair',
      nvidia: NV,
    }));

    await hydrateVault();

    expect(useVault()).toBe(false);
    expect(loadLink().key).toBe('');
    expect(loadLink().nvidia).toBe('');
    expect(getPhonePairKey()).toBe('');
    expect(authHeaders()['X-Roohu-Phone']).toBeUndefined();

    saveLink({ ...loadLink(), key: 'new-pair-secret' });
    expect(JSON.parse(localStorage.getItem('ultron.phone') || '{}').key).toBe('legacy-pair');
  });

  it('migrates legacy plaintext secrets from localStorage into Keystore on startup', async () => {
    localStorage.setItem(
      'ultron.phone',
      JSON.stringify({ address: 'https://my-pc.tail1.ts.net', standalone: false, key: 'legacy-pair', nvidia: NV }),
    );
    localStorage.setItem('ultron.phone.pckeys', JSON.stringify({ openrouter: 'or-legacy' }));

    await hydrateVault();

    expect(localStorage.getItem('ultron.phone')).not.toContain('legacy-pair');
    expect(localStorage.getItem('ultron.phone')).not.toContain(NV);
    expect(localStorage.getItem('ultron.phone.pckeys')).toBeNull();
    expect(JSON.parse(localStorage.getItem('ultron.phone') || '{}').address).toBe('https://my-pc.tail1.ts.net');
    expect(loadLink().key).toBe('legacy-pair');
    expect(loadLink().nvidia).toBe(NV);
    expect(pcKeys().openrouter).toBe('or-legacy');
    expect(nativeVault.stored).toContain('legacy-pair');
    expect(nativeVault.stored).toContain('or-legacy');
  });

  it('stores copied PC keys in Keystore vault and blocks non-tailnet addresses in checkLink', async () => {
    const f = vi.fn(async (url: string) => {
      if (url.endsWith('/v1/ultron/phone')) return new Response(JSON.stringify({ paired: true }));
      if (url.endsWith('/v1/ultron/phone/keys')) return new Response(JSON.stringify({ nvidia: NV, paid_available: ['claude'] }));
      return new Response('{}');
    });
    vi.stubGlobal('fetch', f);

    saveLink({ ...loadLink(), address: 'http://evil.example.com', key: 'pair-1234567890123456', standalone: false });
    expect(await checkLink()).toBe(false);
    expect(f).not.toHaveBeenCalled();

    saveLink({ ...loadLink(), address: 'https://my-pc.tail1.ts.net', key: 'pair-1234567890123456', standalone: false });
    expect(await checkLink()).toBe(true);
    await copyPcKeys('https://my-pc.tail1.ts.net', 'pair-1234567890123456');
    expect(localStorage.getItem('ultron.phone.pckeys')).toBeNull();
    expect(pcKeys().nvidia).toBe(NV);
    expect(nativeVault.stored).toContain(NV);
  });

  it('fails closed when Keystore migration fails and never exposes legacy plaintext secrets', async () => {
    nativeVault.failWrite = true;
    localStorage.setItem(
      'ultron.phone',
      JSON.stringify({ address: 'https://my-pc.tail1.ts.net', standalone: false, key: 'legacy-pair', nvidia: NV }),
    );
    localStorage.setItem('ultron.phone.pckeys', JSON.stringify({ openrouter: 'or-legacy' }));

    await hydrateVault();

    expect(useVault()).toBe(false);
    expect(nativeVault.stored).toBe('');
    // Legacy bytes are left untouched for recovery, but Android never reads or returns them.
    expect(JSON.parse(localStorage.getItem('ultron.phone') || '{}')).toMatchObject({ key: 'legacy-pair', nvidia: NV });
    expect(JSON.parse(localStorage.getItem('ultron.phone.pckeys') || '{}')).toEqual({ openrouter: 'or-legacy' });
    expect(loadLink().key).toBe('');
    expect(loadLink().nvidia).toBe('');
    expect(pcKeys().openrouter).toBeUndefined();
    expect(getPhonePairKey()).toBe('');
    expect(authHeaders()['X-Roohu-Phone']).toBeUndefined();

    saveLink({ ...loadLink(), claude: CL });
    expect(loadLink().claude).toBe('');
    expect(JSON.parse(localStorage.getItem('ultron.phone') || '{}').claude).toBeUndefined();
  });

  it('refuses fresh Android secret saves and PC-key copies when Keystore writes fail', async () => {
    nativeVault.failWrite = true;
    vi.stubGlobal('fetch', async () => new Response(JSON.stringify({ nvidia: NV })));

    saveLink({ ...loadLink(), address: 'https://my-pc.tail1.ts.net', key: 'new-pair-123456', claude: CL });
    await new Promise((r) => setTimeout(r, 0));

    expect(useVault()).toBe(false);
    expect(JSON.parse(localStorage.getItem('ultron.phone') || '{}').key).toBeUndefined();
    expect(JSON.parse(localStorage.getItem('ultron.phone') || '{}').claude).toBeUndefined();
    expect(loadLink().key).toBe('');

    expect(await copyPcKeys('https://my-pc.tail1.ts.net', 'new-pair-123456')).toBe(false);
    expect(localStorage.getItem('ultron.phone.pckeys')).toBeNull();
    expect(pcKeys().nvidia).toBeUndefined();
  });
});
