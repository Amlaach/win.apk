# Win.apk's browser extension: App Links open in the app

On a phone, a link to a site an installed app verified as its own (an Android App Link,
`android:autoVerify="true"`) opens in the app, wherever it is clicked: an e-mail sign-in link reaches the
app, which reads its one-time code. Windows sends every `https` link to the default browser, and a desktop
program cannot claim one domain's links. So such a link loaded as a page, usually the site's 404
(GitHub #348).

This extension (Chrome and Edge, Manifest V3) brings back the phone's behaviour:

1. Win.apk.exe is its native messaging host (`com.winapk.applinks`, `windows/launcher/app_links.h`). The
   launcher registers it under `HKCU\Software\Google\Chrome\NativeMessagingHosts` and
   `HKCU\Software\Microsoft\Edge\NativeMessagingHosts` while Settings > Links > "Open app links in the app"
   is on (the installer's Tasks page turns it on and offers the extension once).
2. `background.js` asks the host for the links the installed apps declare (each app's `applinks.txt`,
   written at install: every autoVerify host with the start of the paths its filters take) when the browser
   starts, and when a tab opens straight to a web address while the list is two minutes old: the list changes
   only with an install, and a new app's link reaches the browser only as a tab opened for it, which is then
   looked at again with the new list. There is no timer. Win.apk.exe runs only for that moment. A domain whose site already said it does not vouch for the app is
   left out.
3. Those links are blocked before the browser sends them (`declarativeNetRequest` block rules on the main
   frame, which the browser applies even while the service worker sleeps): a one-time link is not spent by
   the browser before the app gets it. The tab shows `open.html`, which asks the host to open the
   link. Win.apk decides as a device's verifier does (`AppLinks.outsideCheck`): one of the app's
   VIEW + BROWSABLE + DEFAULT filters takes the URL, and the site's `/.well-known/assetlinks.json` names the
   app and its signing certificate (the verdict is kept a week per domain). The app starts with the link,
   or the running app gets it and comes forward. The tab then goes back, or closes when the link opened it.
   A link no app takes is let through once (a session `allow` rule for that URL, for a minute) and loads
   as a page, as without the extension.

Nothing but those links leaves the browser: every other navigation is only compared with the list.

## Privacy

The extension collects no data and sends nothing to any server. It talks only to Win.apk on the same PC,
through the browser's native messaging: it asks for the list of sites the installed Android apps declare,
and hands Win.apk a link of one of those sites to open in its app. Every other page you visit is only compared
with that list inside the browser, and is neither recorded nor sent. The list is kept in the extension's local
storage. Win.apk itself asks the site of such a link for its `/.well-known/assetlinks.json`, as Android does,
and keeps the answer on your PC for a week.

## Publishing

The extension is in the Chrome Web Store as `bdngdfngdilnklnficaknaacdbidikhg`
(`kChromeStoreId` in `windows/launcher/app_links.h`; the host's manifest allows only the stores' IDs). Edge
installs it from there too, after "Allow extensions from other stores", with the same ID, so Settings opens
that page for Edge as well. Should it be published in Edge Add-ons, that store's own ID goes in
`kEdgeStoreId`, and Settings then opens Edge Add-ons for a user whose default browser is Edge. Package the
store copy with

```sh
windows/browser-extension/package.sh out/winapk-applinks.zip
```

## Developing

`dev-key.txt` is the public key of a developer build, whose ID is `bcgllifpbjhfbgjihchlnfgildfmloop`.
`package.sh --dev <dir>` writes an unpacked copy with that key. Load it in the browser's extensions page
(Developer mode > Load unpacked), and start the launcher once with `WINAPK_APPLINKS_DEV=1`, so that the host's manifest
allows that ID. An ordinary install never allows it.
