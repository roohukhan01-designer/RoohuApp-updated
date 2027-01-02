import { expect, it, vi } from 'vitest';

const native = vi.hoisted(() => ({ calls: [] as [string, unknown][], fail: false }));
vi.mock('@tauri-apps/api/core', () => ({
  Channel: class {},
  invoke: async (c: string, a: unknown) => {
    native.calls.push([c, a]);
    if (native.fail) throw { message: 'off' }; // as Android's plugins do
    if (c === 'plugin:ultronpilot|captureScreen') return { image: 'jpeg-base64' };
    return { said: 'Alarm set.' };
  },
}));

import { loadLink } from './phone';
import { captureScreen, fly, pilotRoutes, isPhoneActionRequest, isScreenQuestion } from './pilot';

const NV = `nvapi-${'a'.repeat(40)}`;
const link = { ...loadLink(), nvidia: NV, gemmaFirst: true };

it('hands the request and only cloud AIs to the phone', async () => {
  expect(pilotRoutes(link, {}).every((r) => r.url.startsWith('https://') && r.key === NV)).toBe(true);
  expect(pilotRoutes(link, {}).length).toBeGreaterThan(0);
  // A model that can find its way around a phone, not the light one that taps at random.
  expect(JSON.parse(pilotRoutes(link, {})[0].body).model).toBe('nvidia/nemotron-3.5-super-vl-120b-a12b');
  expect(await fly('set an alarm', link, new AbortController().signal)).toBe('Alarm set.');
  expect(native.calls[0]).toMatchObject(['plugin:ultronpilot|fly', { request: 'set an alarm' }]);
});

it('says what is missing', async () => {
  native.calls.length = 0;
  expect(await fly('x', { ...link, nvidia: '' }, new AbortController().signal)).toContain('AI key');
  expect(native.calls).toEqual([]);
  native.fail = true;
  expect(await fly('x', link, new AbortController().signal)).toContain('switched off');
});

it('does not send screenshots to an unknown custom model', () => {
  const customOnly = { ...link, nvidia: '', openrouter: '', google: '', paid: 'other' as const, cloudKey: 'custom-key' };
  expect(pilotRoutes(customOnly, {})).toEqual([]);
});

it('keeps only models explicitly listed as Pilot vision routes', () => {
  const mixed = { ...link, nvidia: NV, google: 'AIza-test-key', openrouter: 'sk-or-test-key', paid: 'other' as const, cloudKey: 'custom-key' };
  const models = pilotRoutes(mixed, {}).map((route) => JSON.parse(route.body).model);
  expect(models).toEqual(expect.arrayContaining([
    'nvidia/nemotron-3.5-super-vl-120b-a12b',
    'nvidia/nemotron-3.5-super-vl:free',
    'gemini-3.8-flash',
  ]));
  expect(models).not.toContain('custom-model');
});

it('recognizes direct phone actions but not how-to questions', () => {
  expect(isPhoneActionRequest('Roohu, open Instagram and like the latest post')).toBe(true);
  expect(isPhoneActionRequest('please turn on Wi-Fi')).toBe(true);
  expect(isPhoneActionRequest('Can you open Spotify?')).toBe(true);
  expect(isPhoneActionRequest('Tell me how to open Spotify')).toBe(false);
  expect(isPhoneActionRequest('download this file')).toBe(true);
  expect(isPhoneActionRequest('How do I open Instagram?')).toBe(false);
  expect(isPhoneActionRequest('What is Spotify?')).toBe(false);
  expect(isPhoneActionRequest('Start a new chat')).toBe(false);
});


it.each([
  'What is on my screen?',
  "What's showing on my phone screen?",
  'Look at my screen and tell me what you see.',
  'Read my phone screen.',
  'Describe the screen.',
  'Can you see my screen?',
])('recognizes explicit screen-inspection request: %s', (text) => {
  expect(isScreenQuestion(text)).toBe(true);
});

it.each([
  'What is on television?',
  'Look at my camera.',
  'Open my settings.',
  'Read this article.',
  'What do you see in the picture?',
])('does not capture the screen for unrelated request: %s', (text) => {
  expect(isScreenQuestion(text)).toBe(false);
});


it('captures the screen only through the explicit accessibility command', async () => {
  native.calls.length = 0;
  native.fail = false;
  expect(await captureScreen()).toBe('jpeg-base64');
  expect(native.calls[0]?.[0]).toBe('plugin:ultronpilot|captureScreen');
});
