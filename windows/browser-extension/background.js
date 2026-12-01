// Win.apk's browser extension: an App Link opened in the browser goes to the Android app it belongs to
// (GitHub #348), as a phone hands a verified link to its app instead of loading it.
//
// The links come from Win.apk.exe, the native messaging host (windows/launcher/app_links.h): each
// android:autoVerify host of the apps installed in Win.apk, with the start of the paths the app's filters
// take on it. The list changes only when an app is installed or removed, and an app's new link reaches the
// browser only as a tab opened for it (a link clicked in a mail program, or in web mail, opens one). So the
// list is asked for at the browser's start, and when a tab opens straight to a web address and the last
// answer is two minutes old; that tab is then looked at again with the new list (it may be the new app's
// link). There is no timer: with the browser closed, or open and idle, nothing runs. Win.apk.exe runs only
// for the moment of each question; nothing of Win.apk keeps running for the extension.
//
// Those links are blocked before the browser sends them (declarativeNetRequest rules, which the browser
// applies even while this service worker sleeps): a one-time link must not be spent by the browser before
// the app gets it. The tab then shows open.html, which asks Win.apk.exe to open the link. Win.apk decides,
// as a device's verifier does: one of the app's filters takes the URL and the site's assetlinks.json names
// the app. When it does not, the link is let through once and loads. Nothing else is sent anywhere: every
// other navigation is left alone by the browser itself.
'use strict';

const HOST = 'com.winapk.applinks';
const OPEN_PAGE = chrome.runtime.getURL('open.html');
const REFRESH_MIN_MS = 2 * 60 * 1000;
const BYPASS_MS = 60 * 1000;
const BYPASS_FIRST_ID = 1000000;
// A tab this young when the link arrives was opened for the link (by a mail program, or a target=_blank
// link): it closes once the app has the link. An older tab goes back to its page.
const NEW_TAB_MS = 10 * 1000;

let links = null; // [[host, prefix]...] in memory once read; null until the service worker has read its storage
const linksReady = chrome.storage.local.get('links').then((s) => {
  if (links === null) links = Array.isArray(s.links) ? s.links : [];
  return links;
});
const tabBorn = new Map(); // tab id -> time it was created
const firstSeen = new Set(); // tabs whose first navigation was seen
const passed = new Map(); // url -> time: links Win.apk did not take, let through (letThrough)

// Whether `url` was let through in the last minute; the first navigation to it takes the pass.
function takePass(url) {
  const at = passed.get(url);
  passed.delete(url);
  return at !== undefined && Date.now() - at < BYPASS_MS;
}

function hostCovered(host, declared) {
  host = host.toLowerCase().replace(/\.$/, '');
  if (declared.startsWith('*.')) {
    const base = declared.slice(2);
    return host === base || host.endsWith('.' + base);
  }
  return host === declared;
}

// Whether the URL is one of the links: http or https, a covered host, and a path (with its query) that
// starts with the link's prefix. The same test as the rules below make.
function isLink(url, list) {
  let u;
  try {
    u = new URL(url);
  } catch (e) {
    return false;
  }
  if (u.protocol !== 'https:' && u.protocol !== 'http:') return false;
  const rest = u.pathname + u.search;
  return list.some(([h, p]) => hostCovered(u.hostname, h) && rest.startsWith(p || '/'));
}

// One block rule per scheme and link: "|https://host/prefix", or "||domain/prefix" for "*.domain".
function rulesFor(list) {
  const rules = [];
  let id = 1;
  for (const [h, p] of list) {
    const path = p || '/';
    const filters = h.startsWith('*.') ? ['||' + h.slice(2) + path] : ['|https://' + h + path, '|http://' + h + path];
    for (const urlFilter of filters) {
      rules.push({ id: id++, priority: 1, action: { type: 'block' }, condition: { urlFilter, resourceTypes: ['main_frame'] } });
    }
  }
  return rules;
}

async function applyRules(list) {
  const old = await chrome.declarativeNetRequest.getDynamicRules();
  await chrome.declarativeNetRequest.updateDynamicRules({
    removeRuleIds: old.map((r) => r.id),
    addRules: rulesFor(list),
  });
}

async function refresh() {
  let list = [];
  let on = false;
  let reached = false;
  try {
    const r = await chrome.runtime.sendNativeMessage(HOST, { type: 'hosts' });
    if (r && Array.isArray(r.links)) {
      list = r.links
        .filter((l) => Array.isArray(l) && typeof l[0] === 'string' && typeof l[1] === 'string')
        .map((l) => [l[0].toLowerCase(), l[1]]);
      on = r.on === true;
      reached = true;
    }
  } catch (e) {
    // Win.apk is not installed here, or its switch is off (the host is not registered): no links.
  }
  const s = await chrome.storage.local.get('links');
  if (JSON.stringify(s.links) !== JSON.stringify(list)) await applyRules(list);
  links = list;
  await chrome.storage.local.set({ links: list, on, reached, at: Date.now() });
}

chrome.runtime.onInstalled.addListener(() => refresh());
chrome.runtime.onStartup.addListener(() => refresh());

chrome.tabs.onCreated.addListener((t) => {
  if (t.id !== undefined) tabBorn.set(t.id, Date.now());
});
chrome.tabs.onRemoved.addListener((id) => {
  tabBorn.delete(id);
  firstSeen.delete(id);
});

function openInApp(tabId, url, blocked) {
  const born = tabBorn.get(tabId);
  const fresh = born !== undefined && Date.now() - born < NEW_TAB_MS;
  const flags = (fresh ? 'new&' : '') + (blocked ? 'blocked&' : '');
  chrome.tabs.update(tabId, { url: OPEN_PAGE + '#' + flags + 'u=' + encodeURIComponent(url) });
}

// A tab's first navigation, to a web address: the list is asked for again when its answer is two minutes
// old, and the tab looked at with the new one. A link of an app installed since was not blocked: the browser
// may have reached its site once before it goes to the app.
async function newTabLink(d) {
  const s = await chrome.storage.local.get('at');
  if (s.at && Date.now() - s.at < REFRESH_MIN_MS) return;
  await refresh();
  if (isLink(d.url, links) && !takePass(d.url)) openInApp(d.tabId, d.url, false);
}

// While the links are in memory, the tab goes to open.html as the navigation starts (the rule blocks its
// request either way); a service worker that woke for it finds the blocked navigation's error instead.
chrome.webNavigation.onBeforeNavigate.addListener(
  (d) => {
    if (d.frameId !== 0 || d.tabId < 0 || d.documentLifecycle === 'prerender') return;
    const born = tabBorn.get(d.tabId);
    const first = born !== undefined && !firstSeen.has(d.tabId) && Date.now() - born < NEW_TAB_MS;
    if (first) firstSeen.add(d.tabId);
    if (links !== null && isLink(d.url, links)) {
      if (!takePass(d.url)) openInApp(d.tabId, d.url, false);
    } else if (first) {
      newTabLink(d);
    }
  },
  { url: [{ schemes: ['http', 'https'] }] }
);
chrome.webNavigation.onErrorOccurred.addListener(
  async (d) => {
    if (d.frameId !== 0 || d.tabId < 0 || !/ERR_BLOCKED_BY_CLIENT/.test(d.error || '')) return;
    if (isLink(d.url, await linksReady) && !passed.has(d.url)) openInApp(d.tabId, d.url, true);
  },
  { url: [{ schemes: ['http', 'https'] }] }
);

// A link Win.apk did not take goes on to the site, once: a session rule lets that URL through for a minute.
async function letThrough(url) {
  const now = Date.now();
  passed.set(url, now);
  const s = await chrome.storage.session.get(['bypass', 'next']);
  const times = s.bypass || {}; // rule id -> time added
  const stale = Object.keys(times)
    .filter((id) => now - times[id] >= BYPASS_MS)
    .map(Number);
  for (const id of stale) delete times[id];
  const id = s.next || BYPASS_FIRST_ID;
  // The URL as a filter: up to a character the filter would read as its own syntax.
  const cut = url.search(/[*^|]/);
  const urlFilter = '|' + (cut < 0 ? url + '|' : url.slice(0, cut));
  times[id] = now;
  await chrome.declarativeNetRequest.updateSessionRules({
    removeRuleIds: stale,
    addRules: [{ id, priority: 2, action: { type: 'allow' }, condition: { urlFilter, resourceTypes: ['main_frame'] } }],
  });
  await chrome.storage.session.set({ bypass: times, next: id + 1 });
  return true;
}

chrome.runtime.onMessage.addListener((m, sender, reply) => {
  if (!m || m.type !== 'bypass' || typeof m.url !== 'string' || sender.id !== chrome.runtime.id) return false;
  letThrough(m.url).then(reply, () => reply(false));
  return true;
});
