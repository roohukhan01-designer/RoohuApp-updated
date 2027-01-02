import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { fetchHistory } from './phone';

describe('phone history recovery', () => {
  const kept = new Map<string, string>();

  beforeEach(() => {
    kept.clear();
    vi.stubGlobal('localStorage', {
      getItem: (key: string) => kept.get(key) ?? null,
      setItem: (key: string, value: string) => kept.set(key, value),
      removeItem: (key: string) => kept.delete(key),
    });
  });

  afterEach(() => vi.unstubAllGlobals());

  it('merges queued phone turns with the PC history without duplicates', async () => {
    const local = { id: 'phone-1', ts: 2, role: 'user', text: 'Play music', from: 'phone' };
    const remote = { id: 'pc-1', ts: 1, role: 'ultron', text: 'Hello', from: 'pc' };
    localStorage.setItem('ultron.phone.queue', JSON.stringify([local]));
    vi.stubGlobal('fetch', async () => new Response(JSON.stringify({ entries: [remote, local] })));

    expect(await fetchHistory()).toEqual([remote, local]);
  });

  it('keeps local history visible when the PC history request fails', async () => {
    const local = { id: 'phone-2', ts: 3, role: 'user', text: 'Remember my preference', from: 'phone' };
    localStorage.setItem('ultron.phone.queue', JSON.stringify([local]));
    vi.stubGlobal('fetch', async () => { throw new Error('offline'); });

    expect(await fetchHistory()).toEqual([local]);
  });
});
