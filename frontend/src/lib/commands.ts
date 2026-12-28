/**
 * Instant phone commands, understood here without an AI: they work at once, offline and with no key.
 * Each pattern must cover the whole sentence; anything longer goes to the AI or to Pilot.
 * Adapted from Vikas Kashyap's Roohu phone app (mobile/src/phone/commands.ts). CommandPlugin.kt does them.
 */
import { invoke } from '@tauri-apps/api/core';

export type Command = { action: string; text?: string; number?: number; hour?: number; minute?: number; app?: string };

/** "7", "7:30 am", "19:05", "noon": the next time the clock shows that. */
export function nextClock(text: string, now: Date, morning = false): Date | null {
  const t = text.trim().toLowerCase().replace(/\./g, '').replace(/\s*o'?clock/, '');
  let h: number, mi = 0, half = '';
  if (t === 'noon' || t === 'midnight') h = t === 'noon' ? 12 : 0;
  else {
    const m = t.match(/^(\d{1,2})(?:[: ](\d{2}))?\s*(am|pm)?$/);
    if (!m) return null;
    h = Number(m[1]);
    mi = Number(m[2] ?? 0);
    half = m[3] ?? '';
    if (h > 23 || mi > 59 || (half && (h < 1 || h > 12))) return null;
    if (half) h = (h % 12) + (half === 'pm' ? 12 : 0);
  }
  const at = new Date(now);
  at.setHours(h, mi, 0, 0);
  // A bare "7" may mean the evening, whichever comes first; "wake me at 7" never does.
  const vague = !half && h >= 1 && h <= 12 && t !== 'noon' && !morning;
  while (at <= now) at.setTime(at.getTime() + (vague ? 12 : 24) * 3600_000);
  return at;
}

const UNIT: Record<string, number> = { s: 1, m: 60, h: 3600 };
const WORDS: Record<string, number> = { a: 1, an: 1, one: 1, two: 2, three: 3, five: 5, ten: 10, fifteen: 15, twenty: 20, thirty: 30 };
const SPAN = String.raw`(\d{1,4}|an?|one|two|three|five|ten|fifteen|twenty|thirty)\s*-?\s*(seconds?|secs?|minutes?|mins?|hours?|hrs?)`;
const seconds = (n: string, unit: string) => (WORDS[n.toLowerCase()] ?? Number(n)) * UNIT[unit[0].toLowerCase()];
const CLOCK = String.raw`([\d:. ]+(?:[ap]\.?m\.?)?|noon|midnight)`;
const NAME = String.raw`([\p{L}\p{M}\p{N} .'&+-]{1,40}?)(?: app)?`;
const PIECE = String.raw`(?:(?:the|this|my) )?(?:song|track|music|video|playback|audio)`;

const alarm = (at: Date | null, text = ''): Command | null =>
  at && { action: 'alarm', hour: at.getHours(), minute: at.getMinutes(), text: text.trim() };
// A reminder is an alarm or timer with your words on it: the clock app rings on time, also after a restart.
// ponytail: so it reaches 24 hours ahead; later days need the calendar.
const DAY = 24 * 3600_000;
const remindIn = (what: string, s: number): Command => (s >= 1 && s * 1000 <= DAY ? { action: 'remindin', number: s, text: what.trim() } : { action: 'toofar' });
function remindAt(what: string, clock: string, tomorrow: boolean, now: Date): Command | null {
  // "tomorrow at 9" is its morning; read it from midnight.
  const from = tomorrow ? new Date(now.getFullYear(), now.getMonth(), now.getDate() + 1, 0, 0, -1) : now;
  const at = nextClock(clock, from, tomorrow);
  if (!at) return null;
  return at.getTime() - now.getTime() > DAY ? { action: 'toofar' } : { action: 'remindat', hour: at.getHours(), minute: at.getMinutes(), text: what.trim() };
}
const torch = (how: string): Command => ({ action: 'torch', number: /on|enable/i.test(how) ? 1 : 0 });
const LIGHT = String.raw`(?:the |my )?(?:flash ?light|torch(?: ?light)?)`;

/** Android settings pages, by what people call them. CommandPlugin.kt has the same names. */
const PAGES: Record<string, string> = {
  '': 'main', phone: 'main', wifi: 'wifi', 'wi-fi': 'wifi', bluetooth: 'bluetooth', display: 'display', screen: 'display', sound: 'sound',
  volume: 'sound', battery: 'battery', storage: 'storage', apps: 'apps', app: 'apps', location: 'location', notification: 'notifications', notifications: 'notifications',
};

type Rule = [string, (m: RegExpMatchArray, now: Date) => Command | null];
const RULES: Rule[] = [
  ['play (?:the |this |my )?(?:song|track|playback|audio)', () => ({ action: 'resume' })],
  [`(?:pause|stop|halt)(?: playing)? ${PIECE}|pause|stop playing`, () => ({ action: 'pause' })],
  [`(?:resume|continue|unpause)(?: playing)? ${PIECE}`, () => ({ action: 'resume' })],
  ['(?:open|find|start) (?:any |some |a |the )?(?:music|songs?|tracks?)', () => ({ action: 'musicchoice' })],
  ['(?:play|put on) (?:me )?(?:(?:any|some|a|the|random) )*(?:music|songs?|tracks?|something)(?: (?:for me|please))?', () => ({ action: 'musicchoice' })],
  ['play (?:any |some |a |the )?(?:music|songs?|tracks?)', () => ({ action: 'musicchoice' })],
  ['(?:(?:play|skip to|go to) )?(?:the )?next (?:song|track|video)|skip (?:this |the )?(?:song|track|video)', () => ({ action: 'next' })],
  ['(?:(?:play|go (?:back )?to) )?(?:the )?(?:previous|last) (?:song|track|video)', () => ({ action: 'previous' })],
  ['(?:turn )?(?:the )?volume (up|down)|turn (up|down) (?:the )?volume|(?:make it |play it )?(louder|quieter)', (m) => ({ action: /up|louder/i.test(m[1] ?? m[2] ?? m[3]) ? 'louder' : 'quieter' })],
  ['(?:set (?:the |my )?|turn (?:the |my )?)?volume (?:to |at )?(\\d{1,3})\\s*(?:%|percent)?', (m) => (Number(m[1]) <= 100 ? { action: 'volume', number: Number(m[1]) } : null)],
  ['mute(?: (?:the )?(?:sound|volume|music|phone))?', () => ({ action: 'volume', number: 0 })],
  [`(?:turn|switch) (on|off) ${LIGHT}|(enable|disable) ${LIGHT}|(?:turn |switch )?${LIGHT} (on|off)`, (m) => torch(m[1] ?? m[2] ?? m[3])],
  [`(?:set|create|make) (?:an |my )?alarm (?:for |at )?${CLOCK}(?: (?:called|named|for|to) (.{1,60}))?`, (m, now) => alarm(nextClock(m[1], now), m[2])],
  [`wake me(?: up)? at ${CLOCK}`, (m, now) => alarm(nextClock(m[1], now, true), 'Wake up')],
  [
    `(?:(?:set|start) (?:a |an )?)?(?:timer (?:for |of )?${SPAN}|${SPAN} timer)`,
    (m) => {
      const s = seconds(m[1] ?? m[3], m[2] ?? m[4]);
      return s >= 1 && s <= 86400 ? { action: 'timer', number: s } : null;
    },
  ],
  [`remind me (?:in|after) ${SPAN} (?:to|about|that) (.{2,100})`, (m) => remindIn(m[3], seconds(m[1], m[2]))],
  [`remind me (?:to|about|that) (.{2,100}?) (?:in|after) ${SPAN}`, (m) => remindIn(m[1], seconds(m[2], m[3]))],
  [`remind me (tomorrow )?at ${CLOCK}( tomorrow)? (?:to|about|that) (.{2,100})`, (m, now) => remindAt(m[4], m[2], !!(m[1] || m[3]), now)],
  [`remind me (tomorrow )?(?:to|about|that) (.{2,100}?)( tomorrow)? at ${CLOCK}( tomorrow)?`, (m, now) => remindAt(m[2], m[4], !!(m[1] || m[3] || m[5]), now)],
  ["what(?:'?s| is) (?:my |the )?battery(?: level| status| percentage)?|how much battery (?:do i have|is left)(?: left)?|(?:my )?battery (?:level|status|percentage)", () => ({ action: 'battery' })],
  ['(?:open|show|go to) (?:the |my )?(?:([\\p{L}-]+) )?settings', (m) => {
    const page = PAGES[(m[1] ?? '').toLowerCase()];
    return page ? { action: 'settings', text: page } : null;
  }],
  // A number only: names need the contacts permission, which comes later.
  ['(?:call|dial|phone) (\\+?[\\d ()-]{3,20})', (m) => ({ action: 'call', text: m[1].replace(/[^\d+]/g, '') })],
  ['play (?!(?:me |a |an |the |some |any |my )*(?:games?|quiz|chess|cards|trivia|music|songs?|videos?|something|anything|along|with|it|that|this|them|one|store)$)(?!.*\\b(?:game|quiz|chess|with me|and then)\\b)(.{2,80})', (m) => {
    const on = m[1].match(/^(.{2,}) (?:on|in|with) (youtube music|youtube|spotify)$/i);
    const raw = (on ? on[1] : m[1]).trim();
    if (/^(?:me )?(?:(?:any|some|a|the|random) )*(?:music|songs?|tracks?|something)$/i.test(raw)) {
      return { action: 'musicchoice', ...(on && { app: on[2].toLowerCase().replace(/\\s+/g, '_') }) };
    }
    const what = (on ? on[1] : m[1])
      .replace(/^me /i, '')
      // "any song of X", "a X song": you want X, any song of theirs.
      .replace(/^(?:(?:any|a|an|one|the|this|some) )?(?:(?:song|track|video)s? (?:called|named|of|by|from) )/i, '')
      .replace(/^(?:any|a|some|one) (.+?) (?:song|track)s?$/i, '$1')
      .trim();
    return what.split(/\s+/).length > 10 ? null : { action: 'playthis', text: what, ...(on && { app: on[2].toLowerCase().replace(/\s+/g, '_') }) };
  }],
  // Last, and only when the phone really has such an app: "open the door" goes to the AI.
  ["(?:what|which) apps (?:do i have|are (?:installed|on my phone))(?: installed)?|(?:list|show)(?: me)? my apps", () => ({ action: 'myapps' })],
  // Opens the Play Store search: you press Install.
  [`install (?!(?:the |an? )?updates?\\b)(?:the )?${NAME}?(?: app)?`, (m) => ({ action: 'install', text: m[1].trim() })],
  [String.raw`(?:find|open|show)(?: me)? (?:the |my )?file (?:called |named )?([\p{L}\p{M}\p{N} ._()-]{2,60})`, (m) => ({ action: 'file', text: m[1].trim() })],
  [String.raw`(?:open (?:google )?maps? and (?:search|find)(?: for)?|navigate to|(?:search|find)(?: for)?(?=.* (?:on|in) (?:the |google )?maps?$)) (.+?)(?: (?:on|in) (?:the |google )?maps?)?`, (m) => ({ action: 'map', text: m[1].trim() })],
  // Two numbers: answered at once, without the AI.
  [String.raw`(?:(?:what(?:'?s| is)|calculate) )?(\d+(?:\.\d+)?) ?(\+|plus|-|minus|x|\*|×|times|multiplied by|/|÷|divided by) ?(\d+(?:\.\d+)?)`, (m) => {
    const [a, b] = [Number(m[1]), Number(m[3])];
    const op = m[2].toLowerCase();
    const r = /^(\+|plus)$/.test(op) ? a + b : /^(-|minus)$/.test(op) ? a - b : /^(\/|÷|divided by)$/.test(op) ? a / b : a * b;
    return { action: 'say', text: Number.isFinite(r) ? `That's ${Number(r.toFixed(6))}.` : "You can't divide by zero." };
  }],
  // By contact name. A name your contacts don't have goes to the AI.
  [String.raw`(?:(whatsapp) (?:voice )?call|(?:call|phone|ring)) (?!(?:me|it|this|that)\b)([\p{L}\p{M}\p{N} .'-]{2,40}?)(?: (?:on|via|through|using) (whatsapp|phone))?`,
    (m) => ({ action: 'callname', text: m[2].trim(), ...((m[1] || m[3]?.toLowerCase() === 'whatsapp') && { app: 'whatsapp' }) })],
  [`(?:open|launch|start) (?:the |my )?${NAME}`, (m) => ({ action: 'open', text: m[1].trim() })],
];

// Not \W: that also strips Hindi letters and vowel signs.
const FILLER = /^[^\p{L}\p{M}\p{N}+]*((hey|ok|okay)\s+)?(roohu[\s,.!]+)?((please|can you|could you)\s+)*|([\s,]+(please|roohu|sir))*[^\p{L}\p{M}\p{N}%]*$/giu;
const ON_PHONE = /\s+(on|in) (my |the |this )?(phone|mobile)$/i;

/** The command *said* is, or null when it is for the AI. *linked*: the PC does these, unless you say "on my phone". */
export function parseCommand(said: string, linked = false, now = new Date()): Command | null {
  const words = said.trim().replace(FILLER, '');
  if (linked && !ON_PHONE.test(words)) return null;
  // "open Spotify and play X" is one request: play X on Spotify.
  const text = words.replace(ON_PHONE, '').trim()
    .replace(/^(?:open|launch|start) (spotify|youtube(?: music)?)(?: app)?,? (?:and |then )+(play .+)$/i, '$2 on $1');
  for (const [pattern, act] of RULES) {
    const m = text.match(new RegExp(`^(?:${pattern})$`, 'iu'));
    const command = m && act(m, now);
    if (command) return command;
  }
  return null;
}

/** Does it. What Roohu says, or null when the phone can't (no such app): then the AI gets the sentence. */
export const runCommand = (c: Command): Promise<string | null> =>
  c.action === 'toofar' ? Promise.resolve('I can set reminders up to 24 hours ahead for now.') :
  invoke<{ said?: string }>('plugin:ultroncommand|run', c).then((r) => r.said || null, () => null);
