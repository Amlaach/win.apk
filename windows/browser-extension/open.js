// The page that stands in for an App Link while Win.apk opens it (background.js): it asks Win.apk.exe to
// open the link in its app; then the tab goes back where it was, or closes when the link opened it. When
// no app takes the link (Win.apk checked its filters and the site's assetlinks.json), the link loads here
// as a page, as it would have without the extension.
'use strict';

const HOST = 'com.winapk.applinks';
const msg = (k, sub) => chrome.i18n.getMessage(k, sub) || k;

document.documentElement.dir = msg('@@bidi_dir');
document.documentElement.lang = chrome.i18n.getUILanguage();
const title = document.getElementById('title');
const note = document.getElementById('note');

// The tab the link opened closes; a tab the user was reading in (a link in web mail) goes back to its page.
const hash = location.hash.slice(1);
const newTab = hash.split('&').includes('new');

// A navigation the extension found blocked left the browser's error page as an entry: back past it too.
const blocked = hash.split('&').includes('blocked');

function leave() {
  const back = blocked ? 2 : 1;
  if (!newTab && history.length > back) {
    history.go(-back);
  } else {
    chrome.tabs.getCurrent((t) => {
      if (t) chrome.tabs.remove(t.id);
    });
  }
}

async function main() {
  let url = '';
  try {
    const at = hash.indexOf('u=');
    url = at < 0 ? '' : decodeURIComponent(hash.slice(at + 2));
    const u = new URL(url);
    if (u.protocol !== 'https:' && u.protocol !== 'http:') throw new Error('not a web link');
  } catch (e) {
    title.textContent = msg('notALink');
    document.body.classList.add('done');
    return;
  }
  title.textContent = msg('opening');
  note.textContent = new URL(url).hostname;
  let r = null;
  try {
    r = await chrome.runtime.sendNativeMessage(HOST, { type: 'open', url });
  } catch (e) {
    r = null;
  }
  if (r && r.opened) {
    document.body.classList.add('done');
    title.textContent = msg('opened', [String(r.app || 'Win.apk')]);
    note.textContent = msg('closing');
    setTimeout(leave, 1500);
    return;
  }
  // Not an app's: the site, once (background.js lets it through).
  await chrome.runtime.sendMessage({ type: 'bypass', url });
  location.replace(url);
}

main();
