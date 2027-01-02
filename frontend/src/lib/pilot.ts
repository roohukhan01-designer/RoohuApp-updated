/** Pilot on the phone: PilotService.kt reads the screen and taps; this hands it the request and the AIs to ask. */
import { invoke } from '@tauri-apps/api/core';
import { errorText, pcKeys, routes } from './brain';
import type { PhoneLink } from './phone';

/** old: Android 10 or earlier. off: not allowed yet in Android's Accessibility settings. */
export const pilotState = (): Promise<'old' | 'off' | 'ready'> =>
  invoke<{ state: 'old' | 'off' | 'ready' }>('plugin:ultronpilot|state').then((r) => r.state, () => 'old');

export const isScreenQuestion = (text: string): boolean =>
  /\b(?:what(?:'s| is) (?:on|showing on) (?:my|the)(?: phone)? screen|what do you see on (?:my|the)(?: phone)? screen|look at (?:my|the)(?: phone)? screen|read (?:my|the)(?: phone)? screen|describe (?:my|the)(?: phone)? screen|can you see (?:my|the)(?: phone)? screen)\b/i.test(text);

export async function captureScreen(): Promise<string> {
  const result = await invoke<{ image?: string }>('plugin:ultronpilot|captureScreen');
  if (!result.image) throw new Error('Android did not return a screen image.');
  return result.image;
}
export const allowPilot = () => invoke('plugin:ultronpilot|allow').catch(() => undefined);

/** Clear imperative phone actions can use Pilot automatically when its accessibility service is already enabled. */
export function isPhoneActionRequest(text: string): boolean {
  const clean = text.trim().replace(/^(?:(?:hey|ok|okay)\s+)?(?:roohu[,:!]?\s+)?/i, '').replace(/^(?:please\s+)?(?:can|could|would) you(?: please)?\s+/i, '');
  if (/^(?:how|what|why|when|where|who|can you explain|could you explain|tell me how|new chat|start (?:a )?new chat|start over|start again)\b/i.test(clean)) return false;
  return /^(?:please\s+)?(?:open|launch|start|go to|tap|click|press|type|search for|look up|find|scroll|swipe|turn on|turn off|enable|disable|send|share|post|like|comment|install|download|change|set|connect|disconnect|play|pause|resume|watch|read|select|choose)\b/i.test(clean);
}

/** The clouds that may drive, in your order. Gemma is too slow for it, so it never does. */
export const pilotRoutes = (link: PhoneLink, pc = pcKeys()) =>
  routes(link, pc, [], 'data:image/jpeg;base64,', false, { temperature: 0, max_tokens: 400 }, true).flatMap((r) =>
    'url' in r && r.vision ? [{ url: r.url, key: r.key, body: JSON.stringify(r.body) }] : [],
  );

/** Does the request; resolves to what Roohu says at the end. */
export async function fly(request: string, link: PhoneLink, signal: AbortSignal): Promise<string> {
  const ways = pilotRoutes(link);
  if (!ways.length) return 'Roohu Drive needs a vision-capable AI key. Add a supported model in Settings, AI and keys.';
  const halt = () => void invoke('plugin:ultronpilot|halt').catch(() => undefined);
  signal.addEventListener('abort', halt);
  try {
    return (await invoke<{ said: string }>('plugin:ultronpilot|fly', { request, routes: ways })).said;
  } catch (e) {
    return errorText(e) === 'off' ? 'Pilot is switched off in Android’s Accessibility settings.' : 'Pilot couldn’t start. Check your AI key in Settings.';
  } finally {
    signal.removeEventListener('abort', halt);
  }
}
