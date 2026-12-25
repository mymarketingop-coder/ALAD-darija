// Settings and the token count, kept by the background page.
const api = globalThis.browser || globalThis.chrome;

const DEFAULTS = {
  key: '', lang: 'ar', ui: 'fr', dub: 100, original: 30,
  status: 'stopped', tabId: null, auto: true, bubble: 56, sync: 'auto', day: '', used: 0, limit: 1000000, exhausted: false
};
const load = () => api.storage.local.get(DEFAULTS);
const save = (values) => api.storage.local.set(values);

/** Google starts a new day at midnight, Pacific time. */
const today = () => new Intl.DateTimeFormat('en-CA', { timeZone: 'America/Los_Angeles' }).format(new Date());

let queue = Promise.resolve();
function countTokens(count) {
  queue = queue.then(async () => {
    const s = await load();
    await save({ day: today(), used: (s.day === today() ? s.used : 0) + count, exhausted: false });
  });
}

function setStatus(status) {
  const values = { status };
  if (/quota|exhaust/i.test(status)) Object.assign(values, { day: today(), exhausted: true });
  return save(values);
}
