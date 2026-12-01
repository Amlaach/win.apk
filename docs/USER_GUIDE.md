# Win.apk user guide

Every screen and setting of Win.apk, for reference. New to Win.apk? Start with
[Getting started](getting-started.md). What apps can and cannot do is on one
page, [Compatibility](APPS.md); problems and bug reports are in
[Troubleshooting](troubleshooting.md).

- [Installing apps](#installing-apps)
- [The Store](#the-store)
- [Running an app](#running-an-app)
- [Managing an app](#managing-an-app)
- [Settings](#settings)
- [Orientation and window size](#orientation-and-window-size)
- [Hebrew and right-to-left](#hebrew-and-right-to-left)
- [Shortcuts and file types](#shortcuts-and-file-types)
- [Permissions](#permissions)
- [Notifications](#notifications)
- [Google account](#google-account)
- [Updates](#updates)
- [Wi-Fi and Bluetooth](#wi-fi-and-bluetooth)
- [Shared storage](#shared-storage)
- [Logs](#logs)
- [Debug mode: the Threads window](#debug-mode-the-threads-window)
- [Removing apps and uninstalling](#removing-apps-and-uninstalling)
- [Where things are](#where-things-are)
- [Command line](#command-line)
- [Troubleshooting](troubleshooting.md) (its own page)

## Installing apps

Win.apk installs four formats:

| File | What it is |
|---|---|
| `.apk` | A plain Android package |
| `.apkm` | A split-APK bundle from APKMirror |
| `.xapk` | A split-APK bundle from APKPure |
| `.apks` | A split-APK bundle made with bundletool |

A bundle holds a base APK and split APKs (languages, screen densities, CPU
architectures). Win.apk picks the splits the app needs here, the way the
Android installer does. Once the app is installed, the library keeps those
APKs, not the bundle: `<app>.apk` and the folder `<app>.splits` beside it,
the very files the app runs from, so the app takes its space on disk once.
Keep the bundle you downloaded if you may want its other parts later.

An app that comes in parts must be installed whole, as Android installs it:
the bundle itself, not one `.apk` taken out of it. Loose `.apk` files of one
app (its base and splits such as `config.arm64_v8a.apk`) install together
when you drop them or choose them together, as `adb install-multiple`
installs them. Win.apk refuses what Android refuses, with Android's reason
in the log: a split on its own ("Full install must include a base package"),
a base that requires its splits without them, such as a Play app's
`base.apk` without its `config.arm64_v8a` part
(`INSTALL_FAILED_MISSING_SPLIT`), and parts of another app or another
version. The app's install from before is then left as it was.

Any of these starts an install:

- double-click an app file in Explorer (see [Shortcuts and file types](#shortcuts-and-file-types)).
  Only the install window opens, not the library;
- drag one or more files onto the library window;
- click **Install app** in the library's toolbar (or press Ctrl+O) and choose files;
- install it from the [Store](#the-store);
- run `Win.apk.exe <file>` from a command line, which is the same as
  double-clicking it.

What happens during an install:

1. Win.apk copies the file into its library
   (`%LOCALAPPDATA%\Win.apk\library`), so you can delete the download.
2. The runtime unpacks the app the way an Android device does, converts its
   DEX code to Java classes, and extracts its icon and name. This takes up to
   a minute for a typical app, longer for very large ones, and happens once
   per app version.
3. If the app has only ARM64 native libraries, their translation to x64
   starts in the background (see [ARM apps](arm-apps.md)).
4. The app gets a tile in the library, a Start menu shortcut under
   **Start > Win.apk Apps** and, unless turned off in the settings, a desktop
   shortcut.

Installs run one at a time, in a small install window:

![The install window while it works: the file's name, Installing… and a progress bar, with Show details and Cancel](images/install-progress.png)

- While it works, the window shows the app's icon and name (the file's name
  for the first seconds, until the app's own are read), a moving bar and one
  line on what it is doing: **Installing…**, then **Getting the app's name
  and icon…**, then **Converting the app's code. This happens once.**, the
  long part. A new app's tile in the library shows its icon from then on too.
- **Show details** opens the install's log as it is written; each install
  window starts with it closed.
- Files opened while an install is under way, from Explorer or by dragging,
  join the same window: the one being installed is at the top, the others
  below it with their state.
- **Cancel** (or closing the window) stops the install after asking. What was
  not installed yet is left out; an app that was being updated keeps its
  previous version.
- When it is done: **Open** starts the app, **Close** closes the window, and
  **Show in library** opens the library with the app selected. With several
  apps each one has its own **Open**.
- An app opened while it is being installed or updated (its shortcut, its
  tile) shows its starting window at once and opens when the install is done,
  as the version just installed. A phone's launcher shows such an app's icon
  greyed out with the install's progress and does not open it until the
  install is done.
- When it fails: one sentence on why, **Report a problem** under it (see
  [Reporting a problem](troubleshooting.md#reporting-a-problem)), **Show log** (the install
  log, in the window) and **Copy details** (the reason, Win.apk's version and
  the end of the log, for a bug report).

Before a file installs, Win.apk reads which app it is (its package and
version), as a phone's package installer does, so an app is known by its
package, not by its file's name: a file of an installed app replaces that app
and keeps the app's data, whatever the file is called, and a file of another
app never replaces an app whose file had the same name (two different
`app-release.apk` files are two apps; the second is named after its package).
To update an app, open or drop a newer file of it: there is no separate
update button. A file older than the installed version asks first (**Replace
... with an older version?**; Enter is **Cancel**), since what the app saved
with the newer version may not work with the older one; **Cancel** keeps the
installed version. A file signed by another developer than the installed
app asks too (**Replace ... with a copy from another developer?**; Enter is
**Cancel**): it would get the app's data, sign-ins included, and a phone does
not install it over the app. So does a file whose signature does not verify.
An app that asks to install such an update (a store, an app's own updater)
gets the same warning, naming the app that asks; an older version it asks
for is refused. An app open in a window has to be closed first; what runs of
it with no window (started in the background for another app, with Google
services on, and Google's own apps) is stopped for the update, as Android
stops an app it updates.

### Apps that install apps

An app store (the built-in [Store](#the-store), Droid-ify, Aurora Store, any
app that installs other apps) installs into the library through Win.apk, the
way Android's package installer does it:

1. The first time, if the store is not allowed to install apps, Win.apk says
   so, as Android does: **For your security, your PC currently isn't allowed
   to install unknown apps from this source.** **Settings** opens the store's
   **Install unknown apps** switch ("Allow ... to install other apps?");
   **Allow** goes on to the install, **Cancel** or **Don't allow** stops it.
   The answer is kept (see [Permissions](#permissions)), so this comes once
   per store, and an update of the store keeps it. The built-in Store and
   the Play Store skip all of these steps, as a phone's own store does.
2. **Do you want to install this app?** (or **Do you want to update this
   app?** when the library has the app): **Install** / **Update**, or
   **Cancel**.
3. The install window shows the install as for a file you opened: the app's
   icon and name, a moving bar, its steps, and **Cancel** until it is too late
   to undo.
4. At the end, **App installed.** (or **App updated.**) with **Open**, which
   starts the app (apps with no launcher icon have none), and **Done**; or
   **App not installed.** with the reason, **Show log**, **Copy details** and
   **Report a problem**.

The store learns the outcome when the install ends, as on a phone, not when
you close the window: it can show the app as installed while the window still
says so. A cancelled install is reported to the store as cancelled. The Play
Store (Google's own, with Google services on) installs and updates with
nothing shown, as it does on a phone.

### Native code and CPU architectures

Android phones use ARM processors; a PC uses x86-64. An app's native code
(`lib/<abi>/*.so` inside the APK) falls into one of these cases:

| The APK has | What Win.apk does |
|---|---|
| No native libraries (Java or Kotlin only) | Runs directly |
| `lib/x86_64` | Loads those libraries directly, at full speed. Win.apk prefers this build whenever the APK or bundle has it |
| Only `lib/arm64-v8a` | Translates the libraries to x64 in the background; the app runs on an ARM64 JIT until the translation is ready |
| Only `lib/armeabi-v7a` (32-bit ARM) | Not supported. The install is refused, as on a phone with no ARM support (`INSTALL_FAILED_NO_MATCHING_ABIS`), and says so; look for an x86_64 or arm64-v8a build |

#### ARM-only apps

An app with only 64-bit ARM libraries starts at once on an ARM64 JIT while
its code is translated for your processor in the background, at the lowest
priority. [ARM apps](arm-apps.md) explains which build of an app to install,
how the translation works, what it does when an app crashes, and the
settings and variables that control it.

## The Store

![The Store: Win.apk's own store app inside the library window, its home page with rows of apps by category](images/store.png)

The **Store** item in the pane opens Win.apk's own store app
([win.apk-store](https://github.com/israel2176/win.apk-store)) inside the
library window, as **Google Play** opens there with Google services on. It is
a Play-style store in Hebrew or English: search any app in Google Play's
catalogue, see its page (screenshots, what's new, ratings and reviews, data
safety and permissions), and download free apps, whose files come from
APKPure. It is part of Win.apk, not an app of your library: it has no tile and
no shortcut, and the Store item is its one way in.

- **The first time** you open the Store, Win.apk downloads the store app from
  its newest release on GitHub and installs it; the page says how far it is
  (**Getting the Store…**, **Downloading the Store…**, **Installing the
  Store…**). The file is installed only at the size and SHA-256 checksum
  GitHub lists for it; one that does not match is deleted and not installed,
  and the page says why, with **Try again**.
- **Updates**: the daily update check (Settings > Updates, **Check for updates
  automatically**) and **Check** there also look for a newer release of the
  store app, and install it the same way, once the Store is not open.
- **Installing an app** from the Store asks nothing more: choosing it in the
  Store is the answer, as a phone's own store installs what you pick in it
  (the Play Store does the same). The Store shows the install and says when
  it is done, and the apps it installs name it as their installer. This holds
  for the Store as Win.apk installed it, the release it checked against
  GitHub; a copy of the Store from elsewhere asks as any other store does
  (see [Apps that install apps](#apps-that-install-apps)).
- Leaving for another item keeps the Store running, as a phone keeps an app
  in the background; the Store item shows it again at once. Closing the
  library window closes it. If it closes, the page says so, with **Open the
  Store**.

The Store needs an internet connection. An older Win.apk's Store (F-Droid's
catalog, `%LOCALAPPDATA%\Win.apk\store\`) is removed the first time this
version starts.

## Running an app

Open an app by double-clicking its tile (or selecting it and pressing Enter),
from its right-click menu, or with its Start menu or desktop shortcut.

Some apps have no screen to open from a launcher: a plug-in, a companion, an
app another app or a link opens. On a phone they have no icon. Opening one
asks **Which screen should open?** and lists the screens other apps may open,
by their names; the one you choose opens from then on (as a phone's shortcut
to that screen would), and **App details > Window > Screen it opens** changes
it. An app with none of those says it cannot be opened: other apps open it.

The app's window opens at once, with the app's name and icon on its title bar
and the icon in its middle, the way a phone shows an app's starting screen;
the app's own content takes its place, in the same window to the eye, as
soon as it has drawn. A start that takes
long says why under the icon: **Converting the app's code. This happens once.** when the
app's code changed, or **Still starting** after twenty seconds. Closing the
window, or Esc, cancels the start. An app that closes itself before it has drawn
(exit code 0: a license check, for one) just closes, as on a phone. If it ends with an
error, before it has drawn or later, the window turns into a short message
(**Wiz didn't start**, **Wiz stopped with an error**) with **Report a
problem** under it, and **Close** and **Show log**; Esc or Enter closes it.

### When an app crashes or stops responding

Win.apk tells you what a phone would, in Android's own words (Hebrew when
Win.apk is in Hebrew):

- **The app crashed** (an error the app did not handle, on any of its threads,
  or its native code faulted): the app closes at once, as on a phone, and
  **Wiz has stopped** appears where its window was, or **Wiz keeps stopping**
  when it crashed less than a minute after its last crash. **App info** opens
  its details page; **Close app**, Enter or Esc closes the message (so does
  five minutes without an answer). **Show log** and **Report a problem** are
  links under the title. A phone shows this message on a repeated crash, and
  on the first one too with Developer options' **Always show crash dialog**;
  Win.apk shows it each time. An app that handles its own crash (shows its
  own crash report, then closes) gets no message, as on a phone.
- **The app isn't responding**: it was given input (a click, a key, typed
  text) and has not taken it for five seconds, as Android counts it.
  **Wiz isn't responding** appears over its window, with **Close app**, which
  ends it, and **Wait** (also Enter and Esc), which leaves it running; if it
  still does not respond, the next input asks again five seconds on. The same
  question comes over the starting window when you click it or press a key
  and the app has not drawn five seconds later (not while Win.apk converts
  the app's code, which a phone does when it installs the app). An app that never draws and
  is given no input keeps its starting window, with **Still starting**,
  until you close it.

Win.apk keeps the Java classes every app loads (the JDK's and the Android
framework's) ready in a file every app start maps, instead of reading and
checking them again each time (class-data sharing): a fifth off a typical
start, and about 30 MB less memory per running app. The installer makes that
file once per Win.apk version, before any app starts: a few seconds of one core
at low priority, and about 40 MB in `%LOCALAPPDATA%\Win.apk\cds`. When the
installer did not (Win.apk copied rather than installed, or the file deleted),
the next app install makes it beside its own work and, if it is not done yet,
waits for it at its end: the install window then says **Getting Win.apk ready.
This happens once.** (a few seconds; at most 30). Nothing of it goes on after the
install window, the app or Win.apk is closed: it is made again next time.

The library marks a running app with a green badge on its tile and counts
them under its title, whether it was opened from the library or from its
own shortcut (a start from a shortcut shows up within two seconds). **Stop** in the tile's right-click menu, or on the
app's details page, closes the app at once, like Android's **Force stop**:
the app is not told, so close its window instead when it has something to
save.

An app comes back where you left it after its process ended without you
closing it, as on a phone: when Windows signs out, restarts or shuts down
with the app's window open (each screen is stopped and saves its state
first), when the app crashed, ran out of memory or was ended from Task
Manager, or when a permission you took away stopped it. Its screens come
back with what they saved (a half-typed text, the item you were on), the
top one first and the ones under it when you go back. A screen that was in
front when the app crashed or was ended does not come back, as Android drops
it. Closing the window (its **X**), **Back** out of the app's first screen,
**Stop** and installing the app again or updating it start it fresh next time.
Win.apk keeps this in `%LOCALAPPDATA%\Win.apk\apps\<app>\task-state.parcel`,
sealed for your Windows account (DPAPI, as your Google account's tokens are:
what you typed is not in a plain file, and another account or PC cannot open
it), until the app is opened again, removed, updated or stopped. Android keeps
it only in memory, until the phone restarts; Win.apk keeps it on disk, across
a Windows restart too, as the app's window was open when Windows ended it.

In an app:

| You do | The app sees |
|---|---|
| Click, drag (the left button) | A finger touch and drag |
| Touch the screen, with one finger or several | Each finger is a finger: two thumbs on two on-screen sticks, a two-finger pinch or turn. A finger on the title bar or the window's edge moves and resizes the window, as everywhere |
| A pen | A stylus, with its pressure; turned over, an eraser; its barrel button is the stylus button |
| Mouse wheel, a two-finger scroll on a touchpad | A scroll at the pointer. An app whose views take no scroll (many custom lists and canvases) gets a short finger drag instead, so it scrolls too |
| **Ctrl**+wheel, a pinch on a precision touchpad | A two-finger pinch around the pointer: maps, pictures and pages zoom |
| Right click | A mouse's secondary button: what a long press opens (a context menu, a list item's long-click action), and an app that reads mouse buttons gets it. The middle button is the tertiary one |
| Move the pointer over the app | The pointer hovers: tooltips and hover highlights |
| Keyboard | Key presses, and the characters your keyboard layout types, into text fields: dead keys (an accent, then the letter), AltGr, Caps Lock |
| An input method (Chinese, Japanese, Korean, handwriting, dictation, the emoji panel) | Text. The text being composed shows in the field itself, as on a phone; the input method can also reread and change text already typed (reconversion, corrections), and it is told what the field is for (a number, a phone number, an e-mail address, a web address, a search). In a password field no input method composes: what you type goes in as typed. A field that is not a text field the app draws itself shows it in a small window of Windows' until it is final |
| Touch a text field on a PC with a touchscreen | Windows' touch keyboard opens, where a phone would open its keyboard (with digits for a number field, the @ key for an e-mail address, as Windows lays it out for its own fields), and closes when the app closes its keyboard or the field goes. Windows decides as for its own programs: with a keyboard attached it may not open (Settings > Time & language > Typing > Touch keyboard) |
| **Escape**, **Alt+Left**, the mouse's back button | Android's Back |
| **Ctrl+Shift+F12** | A snapshot of the display for a problem report: the app's picture as it drew it and the window as you see it, in the logs folder (`snapshot-<app>-<time>-frame.png` and `-window.png`), with a line in the app's log giving its density and the scale it is shown at. A short sound says it is saved |
| Close the window | The app quits as an Android app leaves the screen: the window goes at once, the app is paused, stopped and destroyed (so it saves what it saves on a phone), and then it ends. An app that does not answer is ended after two seconds |
| Minimize the window | The app goes to the background (paused and stopped), and comes back when you restore the window |
| Resize or snap the window | A display of the new size; the app lays itself out again |
| Maximize the window | The phone turned on its side, as large as the screen: the app lays itself out for landscape. An app that only works upright stays upright, as tall as the screen |

Notes on input:

- The left mouse button is a finger, not a mouse, because that is what Android
  apps are made for: a list scrolls when you drag it. The right and the middle
  button are a mouse's buttons. A game that reads its input itself (a
  `NativeActivity` engine) gets the left button as a finger and the wheel, and
  no right button or hovering.
- A touchpad's two-finger scroll and pinch arrive the way Windows reports them
  to every program, as wheel steps and Ctrl+wheel; the fingers on the pad are
  not fingers on the app.
- Ctrl+wheel zooms in steps: the two fingers it stands for are lifted and set
  down again when they reach the window's edge, which an app may show as a
  short pause in a long zoom.
- The list of an input method's candidates opens under the caret of an
  ordinary text field. For a field the app draws itself (Jetpack Compose) it
  opens where the mouse pointer last was on the app.
- A pen held above the screen without touching it is not reported to the app.

What an app can use (sound, video, the camera, Bluetooth and the rest) is
listed in [Compatibility](APPS.md#what-works).

An app runs once at a time. Starting it again (from a shortcut or the
library) brings the running window to the front.

Closing the library while an app is still running, while an install is
under way, or while Win.apk's update or the Store's app is downloading, only
hides it: Win.apk stays until those finish, so it can still report an app
that stops with an error, and the update's installer still runs once it is
downloaded.

When Win.apk ends (the library closed and no app open), everything it
started in the background ends with it: the translation of ARM apps, the
system broker and the Google account's service, and a background update
window (**Update apps in the background**) with Google's apps it started.
Nothing of Win.apk goes on running with nothing on screen; translation goes
on where it was the next time, and a Play Store update cut off half way is
cut off as when a phone is switched off: the Play Store tries it again
later. Once you close the library, no new background update window starts
until you open Win.apk again (an app you leave open still has its own Google
services, which run the Play Store's jobs that are due).

Apps run with your Windows user account's permissions. There is no
phone-style sandbox: install only apps you trust ([`SECURITY.md`](../SECURITY.md)).

### Library keyboard shortcuts

| Keys | Action |
|---|---|
| Arrow keys, Home, End, Page Up/Down | Move between apps |
| Enter | Open the selected app |
| Alt+Enter | The selected app's details |
| Menu key, Shift+F10 | The selected app's right-click menu |
| Ctrl+O | Add an app from a file |
| Ctrl+1, Ctrl+2 | The Library and the Store |
| Ctrl+, | Settings |
| Ctrl+L | The log window, on the newest log |
| Ctrl+T | The Threads window, on every running app (with **Debug mode** on) |
| Esc, Backspace, Alt+Left, the mouse's back button | On a details page: back |
| Tab, Space, Enter | On a page: move between its controls and use them |

## Managing an app

Right-click an app's tile for its menu: the app's icon, name and version at
the top, then **Open**, **Stop** (while it runs), **App details** and
**Remove**, each with its icon and shortcut. It follows the theme and, in
Hebrew, opens to the left.

Win.apk asks its questions in dialogs of its own, in the same look as the
library, light or dark and mirrored in Hebrew: **Remove**, **Clear library**,
**Stop installing?**, signing out of Google, an error with **Show log**, an
app asking to install, update or remove another app, and the permission
questions apps ask. The accent button comes first; for anything that removes
something, Enter picks **Cancel**. The button Enter picks has the focus ring
when the dialog opens. Esc or the window's ✕ closes a dialog without an answer.

**App details** (also Alt+Enter) is a page in the library, with a back arrow:

![An app's details page: Window, Shortcut, Troubleshooting and Storage sections](images/details.png)

| Section | What it holds |
|---|---|
| Window | **Screen it opens** (only for an app with no screen to open from a launcher): the screen chosen when it was first opened, with **Change…**. **Orientation**: the settings' default, portrait or landscape for this app only (an app whose manifest fixes one shows **Portrait – required by the app** or **Landscape – required by the app** instead). **Window size**: the size the app's window was last given, with **Reset** |
| Permissions | A switch per permission the app was asked for or granted, and **Reset permissions**; see [Permissions](#permissions) |
| Shortcut | **Desktop shortcut**: adds or removes the app's desktop shortcut. The Start menu one is always there |
| Performance | Only for an app with only ARM code: **Optimizing for this PC…** while its translation runs in the background (with the parts done so far), and **This app has only ARM code** when a library is too large to translate whole, so an x86_64 build of the app, if one exists, runs faster. See [ARM apps](arm-apps.md) |
| Troubleshooting | **Log** (View the app's recent logs): **Show log** opens the log window on the app's last run (or its install, before the first run). **Report a problem** (opens a GitHub issue with the app's details and log): for a problem met inside the app; see [Reporting a problem](troubleshooting.md#reporting-a-problem). With **Debug mode** on in Settings, **Threads** opens the [Threads window](#debug-mode-the-threads-window) on this app |
| Storage | **The app's file** (**The app's files** for one that came as a bundle: its `.apk` and splits): its size, and **Show** opens Explorer on it. **Run files**: what Win.apk prepared to run the app, its folder under `apps\`, and **Open** |
| Manage | **Stop** (while it runs) and **Remove** |

Each action has one place: the details page, plus the right-click menu for
the four above. An app's log is on its details page (**Troubleshooting >
Show log**); Ctrl+L opens the log window on the newest log.

## Settings

**Settings**, at the bottom of the navigation pane (or Ctrl+,), is a page of
its own. Each setting takes effect the next time an app opens unless noted.

![Settings: Appearance (theme, language) and Apps (app window size, default orientation, Windows folders, ARM translation, shortcuts)](images/settings.png)

| Section | Setting | What it does |
|---|---|---|
| Appearance | **Theme** | Follow Windows (the default), Light or Dark. Applies at once |
| Appearance | **Language** | Follow Windows (the default), Hebrew (עברית) or English. Applies at once; see [Hebrew and right-to-left](#hebrew-and-right-to-left) |
| Apps | **App window size** | The size apps open at, in dp (density-independent pixels, as on a phone). **Auto** is 360 × 800 dp. Presets range from 320 × 480 to a 10-inch tablet. An app whose window you resized opens at its saved size |
| Apps | **Default orientation** | Portrait or landscape, for every app that has no choice of its own. The default is portrait, the shape of a phone, which is what apps are laid out for. Apps that require an orientation always open in it; an app's details page changes it for that app |
| Apps | **Use my Windows folders** | On: apps' shared storage (Downloads, Pictures, Documents, Music, Movies) is your own Windows folders. Off: each is an empty folder of Win.apk's own, and your files stay where they are. See [Shared storage](#shared-storage) |
| Apps | **Report Google Play as the installer** (on) | Apps you install are told Google Play installed them, as `adb install -i com.android.vending` does on a phone; some apps (banks such as bit and Bank Hapoalim) otherwise stop at "reinstall the app from the store". This holds for every app, whichever store installed it (Win.apk's Store, F-Droid, Aurora): some apps protected by Google Play close when another store installed them. Off: an app another store installed names that store, and the rest name no installer, as a sideloaded app. Takes effect the next time an app opens |
| Apps | **Speed up ARM apps** (on) | Translates ARM code to your PC's code in the background, at low priority, so apps run faster. Off: no translation is started, one under way stops before its next part (and goes on where it was once this is on again), and translations already made are still used. See [ARM apps](arm-apps.md) |
| Apps | **Desktop shortcut for new apps** | Every app gets a Start menu shortcut; this adds one on the desktop too |
| Apps | **Open .apk, .apkm, .xapk and .apks files with Win.apk** | Makes Win.apk the default program for the four formats |
| Links | **Open app links in the app** (off; the installer's box, unticked, turns it on) | A link that belongs to an app you installed opens in that app instead of the browser, with no pasting. Needs Win.apk's extension in Chrome or Edge; turning it on opens the extension's page, and **Get the extension** opens it again. See [Links to apps](#links-to-apps) |
| Stores | **OgenPlay (another party's store)** (off) | Shows OgenPlay (ogenplay.com, `com.ogenplay.app`) in the pane under Google Play, opened inside the library window as Google Play is, and lets it install apps. Anyone can publish apps in such a store and Win.apk does not check them, so turning it on first asks, with a warning; an app you install runs on the PC with your access to your files. Installer's page: the same switch (off unless ticked). With no OgenPlay installed, its item says where to get it (**Open its site**); only the copy its developer signed is shown as the store. Opened from the pane, its "Install unknown apps" is turned on (once, as for Win.apk's own Store; a later "Don't allow" stays). Its installs go on without the "Do you want to install this app?" question, with the install window's progress, except for an app asking for a guarded permission (all files, display over other apps, install apps, accessibility, SMS, call log...) or a second install within a minute, which ask. The apps it installs name OgenPlay as their installer, even while **Report Google Play as the installer** is on. Off: its item goes and it installs as any other app ("Install unknown apps"); the apps it installed stay. For every installer: an update signed by another key than the installed app, or an older version, is refused, as on a phone |
| Links | **Open a link…** | A link that opened in the browser instead of its app (a sign-in link from an e-mail): paste it (the field starts with a copied link) and it opens in the app it belongs to; otherwise the InfoBar says no app opens it. See [Links to apps](#links-to-apps) |
| Google account | **Sign in**, **Add another account**, **Sign out**; **Use Google services (experimental)** (off), and with it on **Update apps in the background** (on: every few hours while Win.apk is open, even with only an app or the install window showing, and the PC is on mains power with a network, Google services start for a few minutes so that the Play Store can update apps; closing Win.apk stops them, and nothing runs once it is closed: there is no scheduled task or service), and **Google services setup** | See [Google account and Google services](google-services.md) |
| Troubleshooting | **Logs** | Opens the `logs` folder in Explorer, to attach files to a bug report |
| Troubleshooting | **App data** | Opens `%LOCALAPPDATA%\Win.apk` |
| Troubleshooting | **Debug mode** | Off by default. For developers: apps opened from now on report every thread they have, with its Java and native stack, to the [Threads window](#debug-mode-the-threads-window). With it on, a **Threads** row under it opens that window on every running app |
| Troubleshooting | **Clear library** | Uninstalls every app of the library and removes its shortcuts (app data is kept; Google's apps stay with Google services) |
| Updates | **Check** | Asks GitHub for the newest release at once, of Win.apk and of the [Store](#the-store)'s app. The row shows this copy's version and the last check's result: up to date, a newer version, or could not check. See [Updates](#updates) |
| Updates | **Check for updates automatically** | On (the default): about once a day, while the library is open, Win.apk checks for a newer release in the background and says so in the InfoBar. The same check updates the [Store](#the-store)'s app |
| Updates | **Update** | Shown when a newer version is out, with **What's new in** that version below it. Downloads the installer, then runs it and closes Win.apk |
| About | | The version, **Project page** (github.com/israel2176/win.apk) and **Credits and licenses**, which opens `THIRD_PARTY_NOTICES.txt` beside the program (Mac.apk, which Win.apk is built on, and every project the package ships, with their licences; `LICENSE.txt` is Win.apk's own, the GNU AGPL v3.0) |

Settings are stored under `HKEY_CURRENT_USER\Software\Win.apk`.

## Orientation and window size

An app opens in the orientation decided by these rules, first match wins:

1. The orientation the app's manifest fixes for its first activity (a
   portrait-only game always opens portrait).
2. The app's own choice on its details page (**Window > Orientation**).
3. The **Default orientation** setting (portrait by default).

The **App window size** setting gives the phone's dimensions in dp; the
orientation decides which is the width. The app's window opens at that size,
scaled for your monitor. If the window would not fit the monitor's work area,
the app keeps its dp size and is drawn smaller.

The window is the app's display. Dragging an edge, maximizing or snapping
gives the app a display of the new size, and it lays itself out again, as an
Android desktop window does. An app that fixed its orientation keeps its
shape in a window of the other one: it is drawn in the largest box of its
aspect, centred, with black bars around it. The orientation belongs to the
screen on top: when a screen that turned the phone closes (a landscape-only
cheque scanner in a portrait app), the screen under it gets its own back.

Maximizing is turning the phone: the app's display keeps the phone's short
side and becomes as long as the screen is wide (360 x 800 dp becomes about
700 x 360 dp on a 16:9 monitor), so the app shows its landscape layout large,
not a tablet-sized display with its content small. It is drawn sharp, pixel
for pixel: the app gets the density at which that display fills the screen,
as an Android phone whose display size setting changes does (most screens are
made again, keeping what you typed and where you were, as Android does; for
a moment the old picture is shown enlarged). Restoring the window brings back
the phone's own size and density, and so does moving the window to a monitor
with another scale. An app that was maximized when it closed opens maximized
the next time.

The size you settle on is remembered per app and used the next time the app
opens, before the App window size setting. The app's details page shows it and
can reset it; choosing another orientation for the app also forgets it.

## Hebrew and right-to-left

Win.apk speaks English and Hebrew. When the Windows display language is
Hebrew, the installer and the library open in Hebrew; otherwise pick
**Language > עברית** in the settings, and the library switches at once. In
Hebrew every window of Win.apk is laid out right to left: the library, its
pages, the install window, the launch window, the permission questions, menus
and dialogs. So is the installer, title bar included (its icon on the right,
Close on the left, Finish at the bottom left). Logs stay left to right.

An app's window follows Windows' reading layout for right-to-left users: its
title bar is mirrored, while the app draws its own layout as it would on a
phone.

## Language and country

Apps see your Windows display language as the phone's language. The country
an app is told you are in (the one a phone takes from its SIM card and mobile
network) is Windows' **Settings > Time & language > Region > Country or
region**, not the language's: Windows shown in English (United States) with
Country or region set to Israel tells apps Israel, as a phone in English would.
An app that pre-selects your country or allows sign-in only from some countries
goes by it; change it there and open the app again.

## Screen readers

Narrator, NVDA, JAWS and any other UI Automation tool can read an app's
window: its buttons, texts, fields, check boxes, switches, sliders, lists,
tabs and dialogs, as TalkBack reads them on a phone. Each view is named by its
description or its text; a field by the label next to it (or its hint), with
its text as the value; a list row by the texts inside it, read once. Items of
a list say where they are ("3 of 12"), headings are headings, and everything
is read in the order Android reads it (right to left in a Hebrew layout) and in
the app's language, so the screen reader picks a Hebrew voice for a Hebrew
app.

The reader can press a button, check a box, flip a switch, type into a field,
select text, move a slider, open or close what expands, choose a list item or
a tab, and scroll a list or a page. In a text field it reads by character, by
word and by line as the field shows them, and follows the caret and the
selection. It follows the keyboard focus, and speaks what the app announces,
a toast, and a live region's new text (a counter, a status line) as they
change. Apps built with Compose, and other views that describe themselves to
accessibility services, are read the same way. A web page in an app is read
through Edge WebView2's own support.

Nothing of this runs until a screen reader asks for the window: then the app
is told an accessibility service is on, as when TalkBack is turned on, and the
app's log says `a screen reader reads the app`. After a minute in which no
screen reader asks or listens, it is turned off again.

## Shortcuts and file types

- Every installed app gets a shortcut in **Start > Win.apk Apps** with its
  own icon. The shortcut starts the app through Win.apk, with the launch
  window.
- A desktop shortcut is added too when **Desktop shortcut for new apps** is
  on; an app's details page adds or removes it later.
- The installer makes `.apk` files open with Win.apk. The setting
  **Open .apk, .apkm, .xapk and .apks files with Win.apk** extends that to the
  other three, and takes the `.apk` association back if another program took
  it. Double-clicking such a file opens the install window.
- In Explorer's medium, large and extra large icons, and in its preview pane,
  each of these files shows its own app's icon, read from the file without
  installing or running anything (a bundle's own `icon.png` first, else its
  base APK's launcher icon). An icon Android draws as a vector shows the icon
  Win.apk made when the same app was installed, or else Win.apk's file icon;
  WebP icons need Windows' WebP support (the Webp Image Extensions, built
  into Windows 10 1809 and later). Small icons and the details view show
  Win.apk's file icon.
- When Win.apk is updated, it writes every app's Start menu and desktop
  shortcuts again once, so they carry what the new version needs.

## Links to apps

On a phone, a link to a site an app has verified as its own (an Android *App
Link*) opens in the app wherever you click it: a sign-in link an app e-mails
you reaches the app, which signs you in. Windows sends every web link to your
browser, and lets no program take one site's links, so such a link opens as a
web page, usually the site's "page not found", and the app keeps waiting.

**Settings > Links > Open a link…** gives the link to its app:

1. In the e-mail, right-click the link and copy it (or copy the address of the
   page that opened in the browser).
2. In Win.apk, open **Settings > Links > Open a link…**. The field already
   holds the copied link; press **Open**.
3. The app opens with the link, or, when it is open already, comes to the
   front and gets it, as on a phone.

An app gets a link only when Win.apk has checked what a phone checks: one of
the app's screens takes that address, and the site's
`/.well-known/assetlinks.json` names the app and its signing certificate (the
answer is kept a week). Otherwise Win.apk says that no app you installed opens
the link.

### With Win.apk's browser extension

With **Settings > Links > Open app links in the app** on and Win.apk's
extension added to Chrome or Edge (from the Chrome Web Store; Edge installs it
from there too, after "Allow extensions from other stores"), there is nothing
to paste: click the link where you read your mail (Outlook, Gmail in the
browser...), the browser shows "Opening in the app…" for a moment, and the app
opens with the link. The tab closes by itself, or goes back to the page you
were on.

- Only links of the sites and pages your installed apps declare go to Win.apk,
  after the same checks. The browser holds them before it loads them, so a
  one-time link is still unused when the app gets it. Any other link loads in
  the browser as usual.
- The extension asks Win.apk for the list when the browser starts, and when a
  tab opens straight to a web address (a clicked link) and its list is two
  minutes old; nothing runs on a timer, and nothing at all while the browser
  is closed. The first link of an app installed since then still reaches the
  app, after the browser has opened its site once.
- Nothing of Win.apk keeps running for the extension: the browser starts
  Win.apk for a moment when it asks, and Win.apk ends at once.

## Permissions

Apps ask for permissions as on Android. When an app requests a dangerous
permission group, a small window opens over the app with its icon and name,
one question ("Allow Wiz to access this PC's location?"), at most a line on
what it means on a PC, and two buttons:

- **Allow** grants the group. **Don't allow** denies it; a second refusal
  denies it for good and the app is not asked again. Enter means Don't allow,
  so a stray key never grants anything; Esc or closing the window answers
  nothing.
- Location has a **Precise location** switch: off, Allow grants only the
  approximate location. An app that wants location in the background is
  asked for that separately once the foreground permission is granted.
- A permission in a group that already has a granted member is granted
  without asking, as Android does.
- Apps built for Android 5 and older hold what they declare, as on a device.

The groups: storage and media (photos and videos, music and audio, files),
location, camera, microphone, contacts, calendar, phone, call logs, SMS,
notifications, nearby devices, physical activity and body sensors.

The special access a device grants in its Settings app has the same window
here: **All files access**, **Media management**, **Display over other apps**
and **Install unknown apps**. For access Windows cannot provide (notification
access, accessibility services, usage access, Do Not Disturb access), the
dialog says so and grants nothing. For what Win.apk never restricts (battery
optimization, exact alarms, modifying system settings), it says the app
already has it.

Your answers are kept per app, signed, in `%LOCALAPPDATA%\Win.apk\appops`,
and survive restarts and updates. Removing the app forgets them. To change a
permission later, use the app's own **App info** screen (an app that opens
its settings page lands there: a switch per permission, then **Done**) or
**Permissions** on the app's details page in the library, where **Reset
permissions** forgets them all. Turning a permission off stops the app if it
is running, as Android does.

Granting a permission does not create the data behind it: a PC has no
SIM, SMS or sensors, so an app that is granted those finds them empty.
Contacts and the call log are the phone's: one address book and one call log
that every app shares, kept in Win.apk's Android file system
(`%LOCALAPPDATA%\Win.apk\android\data\data\com.android.providers.contacts`).
They start empty; an app with **Contacts** (or **Call logs**) allowed reads
them, and one that may write adds to them, as a contacts app, a dialer or a
backup app does on a phone. Win.apk has no calls of its own, so nothing is
logged unless an app writes it. Unlike a phone, contacts from two accounts are
not merged into one person by matching names; an app that links them (Android's
"Link contacts") still joins them. Two apps that run at the same time see each
other's changes at once only with **Use Google services** on; otherwise an app
sees them the next time it reads. The permission is checked for every app that
asks Android for contacts or the call log, but unlike a phone the address book
is not locked away in a system app: it is a file every app's process opens,
and all apps run as your Windows user, so an app that reads that file directly
is not stopped by a missing **Contacts** or **Call logs** permission. Install
only apps you trust with what is in it. Apps are told of no sensor at all (no accelerometer, gyroscope,
compass, light or step sensor), as on a phone without them: a tilt-steered
game finds none, and an app that needs one says so or leaves that part out.
The camera and microphone use the PC's webcam and microphone, behind
Windows' own privacy switches (Settings > Privacy). An app that asks the
system camera for a picture (a "take a photo" button) gets Win.apk's camera
window: the webcam's picture, **Take photo**, then **Use photo** or
**Retake**; **Choose a file…** sends a picture file instead, for a PC with no
camera or one that faces you. Every webcam is offered to apps both as the
phone's back camera and as its front one, so an app that wants the rear
camera finds one. An app sees the webcam's autofocus and light only when the
webcam's driver offers them; otherwise it is a fixed-focus camera without a
flash. A picture file can stand in for the camera, at the size and in the
form the app asks for (a photo you took with your phone, upright as the phone
saved it): while an app uses the back camera, a **Picture file** button hangs
under its window (inside its corner when the window is maximized), and
**Back to camera** then returns to the webcam. Nothing pops up for apps in
general. **Cheque scanning** in the banks' apps (Hapoalim, Leumi, Mercantile)
needs a sharp picture of the cheque: a webcam that autofocuses at short range
and does 1280×720, or a photo of the cheque taken with a phone. When their scan
screen starts the camera, Win.apk asks **PC camera** or **Picture file…** (most
fixed-focus webcams cannot focus on a cheque held close, and the scanner
rejects blurry pictures). The answer lasts for that scan: once the camera has
been off for a few seconds, the next scan asks again, so a cheque's photo is
never used for the next cheque.
Location comes from
Windows' location service; when Windows denies it, Win.apk opens the Windows
location settings page once per run.

## Notifications

An app's notifications appear as Windows notifications, with the app's name
and icon, and stay in the Action Center until dismissed. Notifications on a
low-importance channel go to the Action Center without popping up. Clicking
one brings the app forward and opens what a tap would open on Android, as
long as the app is running. Apps made for Android 13 or later ask for the
notification permission first; Windows' own notification settings apply on
top of that. A notification's buttons (up to three, as on a phone) are under
it: clicking one does what tapping it does on Android, without bringing the
app forward; a reply button has a text box above the buttons, and what you
type is sent to the app with it, as a phone's inline reply is. Windows takes
the notification away when a button is clicked.

## Google account

**Settings > Google account** signs in with Google (on Google's own page, in a
window of its own: Win.apk never sees the password), adds another account and
signs out. A sign-in that fails says so with the error's code (a WebView2,
network or HTTP code, or Google's own, such as `UNREGISTERED_ON_API_CONSOLE`).

An app that signs in through the browser (for example a game's account login)
and expects the answer at one of its own verified web addresses (Android App
Links) or its own link scheme gets its sign-in page in a Win.apk window instead
of Edge or Chrome, which would only open that address as a web page. When the
page finishes, the window closes and the app gets the answer, as from a
phone's browser. Closing the window, or leaving it for 10 minutes, cancels the
sign-in. One account serves every app, and the account's item at the foot
of the navigation pane, above **Settings**, shows who is signed in (only the
account's picture, or its initial when Google gave none, or the person icon when
no one is; the address shows when you point at it) and opens Settings at the
Google account section. **Use Google
services (experimental)** runs Google's own Play services and Play Store,
which the **Google services setup** page downloads and installs (**Download
all**: the versions chosen for Win.apk, [listed here](google-services.md#the-versions-winapk-installs),
after which the Play Store updates itself and Play services; a copy is
installed only when Google signed it); with it on,
**Google Play** appears under **Store** in the navigation pane and opens the
Play Store inside the Win.apk window, where the library is. Google's three
apps are system components: they have no tile in the library and no
shortcut. The Play Store updates your apps as on a phone, in the background
too (**Update apps in the background**); an app you have open is updated
once you close it when the Play Store asks to wait, else closed for its update.
Win.apk is not a Play Protect certified device and does not pretend to be, so
Gmail and the Play Store may say so.

[Google account and Google services](google-services.md) explains both, the
setup step by step, and what does not work.

## Updates

Win.apk's releases are published on GitHub
([github.com/israel2176/win.apk/releases](https://github.com/israel2176/win.apk/releases)).
**Settings > Updates** shows the version you have and what the last check
found; **Check** checks at once (the Store's app too). With **Check for updates automatically**
on (the default), the library checks about once a day when it opens and every
hour while it stays open, once a day has passed since the last check. The
check downloads only GitHub's list of releases and sends nothing about you or
your apps (the request names itself `Win.apk-updater`). Versions are compared
by their numbers: `v1.1.0-rc1` is newer than 1.0.0.

When a newer version is out, the InfoBar says so with **What's new**, which
opens Settings at Updates: the new version's row with **Update**, and its
release notes as plain text under **What's new in** that version, with a link
to its page on GitHub. **Update** downloads `Win.apk-Setup.exe` from the
release (the button shows how far it is), checks it, runs it and closes
Win.apk so that the installer can replace it. The installer runs only when
its size, its SHA-256 checksum and the version written inside it are the ones
GitHub lists for the release; otherwise it is deleted and the InfoBar says
why. Win.apk's installers are not code-signed yet, and Settings > Updates
says so; a code-signed build of Win.apk will take only an installer signed
by the same signer. A release whose installer has no SHA-256 checksum on
GitHub is not downloaded: its row opens the release page instead. Drafts are
never offered, and pre-releases only while Win.apk has no full release. An installer downloaded earlier is checked
again in the same way before it runs. Your apps and their data are kept. The
update does not start while an app is running or an install is under way:
close the app or wait, then press **Update** again. A downloaded installer is
kept in `%LOCALAPPDATA%\Win.apk\updates` until the update has been installed.

## Wi-Fi and Bluetooth

Apps see the PC's Wi-Fi and the Bluetooth devices paired in Windows Settings.
An app that looks for nearby Bluetooth devices finds the ones in pairing
mode, and when it pairs with one, Windows' own pairing window asks you to
confirm (or to type the device's PIN); nothing is paired without you.
Apps cannot remove a pairing: that is done in Windows Settings only, so
an app never unpairs your headphones or keyboard.
Network names and scan results need location access for desktop apps in
Windows' privacy settings, as Android needs the location permission. What
exactly works is in [Compatibility](APPS.md#the-pcs-hardware).

An app that asks what network it is on is told about the connection your PC
uses for the internet: wired, Wi-Fi, mobile broadband or a VPN, with its
addresses and DNS servers. An app that looks for other devices on the local
network with its own code can join multicast groups as on a phone (Windows
Firewall may first ask whether to let Win.apk through). Android's built-in
service discovery (`NsdManager`, mDNS) is Windows' own: an app finds the
printers, TVs, media servers and other devices that announce themselves on
the local network, and a service the app offers is announced under your PC's
name (Windows 10 version 1809 or later).

Some apps set up a device by joining the device's own Wi-Fi first: a camera,
a smart plug, an OBD car dongle, a robot vacuum. When an app asks to, Win.apk
asks you as a phone does, over the app's window: **Device to use with Wiz**,
the network's name, and that your PC's Wi-Fi is on the device's network
instead of yours while the app uses it. **Connect** joins it (nothing is
saved among your Windows networks); **Cancel**, Enter or Esc does not. The
app is not asked about again for the same network until it is closed. When
the app is done with the device, the device's network goes away, or the app
closes, stops responding and is ended, or crashes, your PC goes back to the
network it was on (a small Win.apk process waits for the app for that).
The app hears that the device is ready only once your PC has an address on
its network. Meanwhile your PC has no internet over
Wi-Fi (a phone keeps its own; a PC has one Wi-Fi connection), unless a cable
carries it. Networks that need a user name (802.1X, Enterprise) and WEP
networks are not joined.

An app's **Print** opens Windows' own Print dialog over the app's window:
choose the printer, its preferences (paper, orientation, colour, two-sided),
the number of copies and the pages, and the app's document is printed on that
printer, as a phone hands it to its print service. Cancelling the dialog
cancels the print. There is no print preview, and pages go to the printer as
pictures of up to 600 dpi. A printer that writes a file, such as Microsoft
Print to PDF, asks where to save it.

Apps use Windows' proxy, as a phone's apps use the one its Wi-Fi settings
name: whatever **Windows Settings > Network & internet > Proxy** says (a
proxy server and its exceptions, a setup script, or automatic detection)
applies to every app's connections made through Android's Java networking
(`HttpURLConnection`, OkHttp and the libraries built on them), and Win.apk
has no proxy setting of its own. An app that picks its own proxy keeps it.
Not covered: an app whose native code opens its own connections, and the
push connection, which takes `WINAPK_PROXY` ([Command line](#command-line)).
Web pages inside apps (WebView, the Google sign-in window) follow Windows'
proxy through Edge's WebView2.

### NFC: reading a card

A phone reads a bank or transit card (Rav-Kav, for example) by holding it to
the phone. On the PC, plug in a USB contactless card reader (an "NFC reader"
such as the ACR122U); Windows installs its driver by itself. While it is
plugged in, apps see an NFC phone: lay the card on the reader when the app
asks you to tap it, and leave it there until the app is done. With no reader,
apps say the device has no NFC, as on a phone without it. A reader Win.apk
does not recognise as contactless can be named with `WINAPK_NFC_READERS`
([Command line](#command-line)). That also works for a contact reader (the
card goes into a slot), but only for cards whose chip offers the app the same
way through its contacts: a Rav-Kav card does not (it answers its transit
commands only through its antenna), so Rav-Kav needs a contactless reader.

## Shared storage

On a phone, apps share folders such as Download and Pictures. Here those
folders are your own Windows folders: `/sdcard/Download`, `Pictures`,
`Documents`, `Music` and `Movies` are links to Windows' Downloads, Pictures,
Documents, Music and Videos, made before an app starts. Anything an app had
saved there earlier is moved into your folders first, never over a file of
yours (a name clash comes in as `name (from Android).ext`). `DCIM` stays
Win.apk's own.

**Settings > Apps > Use my Windows folders** turns this off: each folder
becomes an empty one of Win.apk's own again, and your files stay where they
are.

## Logs

The log window (an app's details page, **Troubleshooting > Show log**, or Ctrl+L) shows
any of Win.apk's logs and follows the end as it is written. Pick the log at
the top left ("Wiz · last run", "Wiz · install", "Google sign-in"…), search
it (every match is marked; Enter or F3 goes to the next, Shift+F3 back),
**Copy** it to the clipboard, or **Open folder** to see the file in Explorer
(`%LOCALAPPDATA%\Win.apk\logs`). Error lines are in red. The install window
and the launch window open the right log themselves when something fails.

![The log window: a log picker, search, Copy and Open folder above an app's log](images/logs.png)

| File | What it records |
|---|---|
| `run-<app>.log` | That app's last run; `run-<app>.1.log` is the run before it |
| `last-run.log` | The app opened most recently (a second name for its `run-<app>.log`) |
| `install-<app>.log` | That app's install or update |
| `gms.log` | The Google account operations run from the settings |
| `google-setup.log` | The checks of the Google services setup |
| `google-download.log` | The Google services setup's downloads (apkeep's output, from APKPure) |
| `system.log`, `services\` | With Google services on: the system broker (its `jobs:` lines: the apps' background jobs it keeps and starts, the Play Store's update checks among them), and the apps it starts for other apps |
| `maintenance.log` | With **Update apps in the background** on: the last background window Win.apk opened |
| `install-helper.log`, `package-backfill.log` | Installs an app itself asked for (a store installing another app: Win.apk asks first; the Play Store Google signed and the built-in Store: no question, as on a phone), and library maintenance |
| `hs_err_pid<n>.log` | A crash report from the Java VM, if the VM itself crashed |
| `crash-<app>-<date>.dmp` | A minidump of the app's process when its native code crashed (the last three per app); attach it to an issue with the log |

## Debug mode: the Threads window

For looking into how an app behaves inside Win.apk. Turn on **Settings >
Troubleshooting > Debug mode**, then open the app (an app that was already
running has to be stopped and opened again). The Threads window opens from
the **Threads** row under the switch (every running app), from an app's
details page (**Troubleshooting > Threads**, that app only) or with Ctrl+T.

- **The app** is picked at the top left: one app, **All apps**, or **Win.apk
  services** (the system broker of "Use Google services (experimental)"). An app is all its
  processes: each `winapk-runtime.exe` that runs it and whatever those
  started (WebView2's processes, an ARM translation worker).
- **Every thread is a row.** The list comes from Windows itself, once a
  second, so no thread of those processes is missing, whether or not the app
  answers. What the app's own debug agent adds: which threads are **Java**
  threads (their Java name, state and daemon flag), which the app's native
  code started (**App native**, with the library and function it started in,
  `libgame.so!render_loop+0x0`), which are the **JVM**'s own (garbage
  collector, compilers), **Win.apk**'s host threads, and **System** ones
  (Windows', the graphics driver's). A Java thread whose Windows thread is not
  known has no thread ID.
- **Columns**: process and its ID, thread ID, name, type, state, CPU % (of
  one core, over the last second), CPU time, priority, where the thread
  started. A click on a column sorts by it; the search box keeps the rows
  that have every word typed (a name, a type, a state, a library, a thread
  ID).
- **A selected thread's stack** is below the list, refreshed every second:
  the Java frames with file and line, the monitor a blocked thread waits for
  and who holds it, the native instruction it is at, the frames its frame
  pointers link, and the code addresses found on its stack (guest code has
  no unwind tables: return addresses stand out, the rest is noise). The
  thread is stopped only for the instant its registers and stack are copied.
- **Pause** freezes the list; **Copy** puts the table and the shown stack on
  the clipboard.

A process opened before debug mode was on has no agent: its threads are
still all listed, with what Windows knows (ID, name, CPU, the module they
started in), and the window says to reopen the app. With debug mode off
nothing is started in the apps: no agent, no pipe.

## Removing apps and uninstalling

- **Remove** (on the app's details page or its right-click menu) asks first
  (**Remove** *app*: "Removes the app and its shortcuts."), then deletes the
  app's APK, run files, icon and shortcuts, and forgets
  its permissions. What the app saved stays, so installing it again picks up
  where it left off, unless you tick **Also remove accounts and data saved by the app**:
  then its data folder (`android\data\data\<package>`) and its folders in
  shared storage (`Android\data` and `Android\obb`) go too, as uninstalling
  does on a phone. Your own files in your Windows folders are never touched.
- **Settings > Troubleshooting > Clear library** uninstalls every app of the
  library and removes its shortcuts (app data is kept). An app whose files are
  in use (it is still running and could not be closed) is left whole, and the
  library names it; close it and clear again. Removing one app works the same
  way: it is removed whole or not at all.
- Uninstalling Win.apk (Windows Settings > Apps) removes the program, its
  Start menu shortcuts, the apps' shortcuts (in Start and on the desktop), the
  app files' thumbnails, and the `.apk`, `.apkm`, `.xapk` and `.apks`
  associations that still open Win.apk (one another program took since is
  left to it). It keeps `%LOCALAPPDATA%\Win.apk`: installing Win.apk again
  brings the apps back, with their shortcuts in Start. Delete that folder to
  remove the apps, their data, the Store and the Google account.

## Where things are

| What | Where |
|---|---|
| Win.apk itself | `%LOCALAPPDATA%\Programs\Win.apk`, or the folder you unzipped |
| Your copy of each APK | `%LOCALAPPDATA%\Win.apk\library\<app>.apk`, and for an app that came as a bundle its splits in `<app>.splits` beside it (the installed APKs themselves, not a second copy) |
| Per-app choices beside the APK | `<app>.label` (name), `<app>.package` (package, version, manifest orientation), `<app>.orientation` (your choice), `<app>.window` (remembered window size) |
| Each app's run files, icon and name | `%LOCALAPPDATA%\Win.apk\apps\<app>` (`applinks.txt`, the sites whose links it takes, for [Links to apps](#links-to-apps); `host-urls\`, a link handed to it while it runs; and `aot-guard.txt`, an ARM-only app's crashes with its translation; `task-state.parcel`, its screens and their saved state after its process ended without you closing it, sealed for your Windows account) |
| The Android file system: apps' data, the installed packages | `%LOCALAPPDATA%\Win.apk\android` |
| Logs | `%LOCALAPPDATA%\Win.apk\logs` |
| The Store's app, as installed (no tile; its download and checksum) | `%LOCALAPPDATA%\Win.apk\library\app.apkstore.*`, `%LOCALAPPDATA%\Win.apk\store-app` |
| The installed-apps registry | `%LOCALAPPDATA%\Win.apk\installed_apps.json` |
| Permission grants | `%LOCALAPPDATA%\Win.apk\appops` |
| The Google account and its tokens | `%LOCALAPPDATA%\Win.apk\gms` |
| The last update check and a downloaded update | `%LOCALAPPDATA%\Win.apk\updates` (`releases.json`, `Win.apk-Setup-<version>.exe`) |
| Shared ARM translations | `%LOCALAPPDATA%\Win.apk\aot-cache` |
| The runtime's caches (fonts, resources) | `%LOCALAPPDATA%\Win.apk\cache` |
| The Java classes every app shares, ready to map (class-data sharing) | `%LOCALAPPDATA%\Win.apk\cds` (`framework-aosp-<key>.jsa`; a `framework-java2d-<key>.jsa` from an older Win.apk is no longer used; delete the folder to have them made again) |
| Settings | `HKEY_CURRENT_USER\Software\Win.apk` (`Theme`, `Language`, `PhoneSize`, `Landscape`, `DesktopShortcut`, `UserFolders`, `AotBackground`, `AutoUpdate`, `LastUpdateCheck`, `GoogleServices`, `DebugMode`, `BrowserAppLinks`, and the library window's size) |
| The browser extension's host (with **Open app links in the app** on) | `%LOCALAPPDATA%\Win.apk\browser\com.winapk.applinks.json`, named by `HKEY_CURRENT_USER\Software\Google\Chrome\NativeMessagingHosts\com.winapk.applinks` and `...\Microsoft\Edge\NativeMessagingHosts\com.winapk.applinks` |
| With Google services on: app uids, the account service, the installer of record, the broker's readiness | `%LOCALAPPDATA%\Win.apk` (`app_uids.properties`, `system_ce\`, `installer-of-record.properties`, `run\`) |
| Start menu shortcuts | `Start > Win.apk Apps` |

`<app>` is the app's package name (`com.waze`) when the file it came from
is named after it, as APK download sites name them, else the file's name up
to its version (`WhatsApp_2.24.1.apk` gives `WhatsApp`). Apps installed
before this keep their folders.

## Command line

```bat
Win.apk.exe                          :: the library
Win.apk.exe app.apk [more files]     :: the install window only, for these files
Win.apk.exe --run <library apk>      :: open an installed app, with its launch window (what its shortcuts do)
Win.apk.exe --run <library apk> --view <url>   :: open it with a link (ACTION_VIEW), as "Open a link" and the extension do
```

One Win.apk serves everything: a second start hands its files, or its wish
to see the library, to the one already running, so files opened together
share one install window.

The runtime can also be run directly, for testing:

```bat
bin\winapk-runtime.exe --apk <file.apk|.apkm|.xapk|.apks> [--data <dir>] [--jdk <dir>] [--lib <dir>] [--install-only]
bin\winapk-runtime.exe [--data <dir>] [--jdk <dir>] [--lib <dir>] --gms <command> [args]
bin\winapk-runtime.exe [--data <dir>] [--jdk <dir>] [--lib <dir>] --verify-apk <file>
bin\winapk-runtime.exe [--data <dir>] [--jdk <dir>] [--lib <dir>] --app-links <library apk> hosts <app folder>
bin\winapk-runtime.exe [--data <dir>] [--jdk <dir>] [--lib <dir>] --app-links <library apk> check <url> <cache folder>
```

| Option | Meaning |
|---|---|
| `--apk` | The app to install and run |
| `--data` | The data folder (default `%LOCALAPPDATA%\Win.apk`) |
| `--jdk` | The Java runtime (default: the `jre` folder next to `bin`, else `JAVA_HOME`) |
| `--lib` | The folder with the framework jars (default: `lib` next to `bin`) |
| `--install-only` | Install and convert the app, write its icon and name, and exit |
| `--gms <command>` | Run a Google Play services command with no app: `status`, `selftest`, `accounts`, `signin-window`, `signin-master` (an account from its e-mail and master token on standard input, for tests), `signout`, `checkin`, `device-id` (`DEVICE_ID`, the Services Framework's `android_id` from its `gservices.db` as a signed decimal, else the layer's own checkin's, and `gsf` or `checkin`; no line when there is none), `license <package> <versionCode>`, `gcmtoken <package>`, `token-service` (the Google token service apps ask for their tokens, started by the first app that needs one; it exits when idle) and the rest of `com.macapk.gms.GmsCli` |
| `--apk-set-to <file> <app.apk>...` | Write each file's package and split name to `<file>`, a line each (`<package>`, tab, `<split>`, tab, `<file>`): how the library tells which of several `.apk` files opened together are one app's parts |
| `--app-links <apk> hosts <folder>` | Write the app's App Links (each `android:autoVerify` host, with the start of the paths its filters take) to `<folder>\applinks.txt` and print them (`LINK` lines: host, tab, path prefix) |
| `--app-links <apk> check <url> <folder>` | Whether the link should open in the app: one of its VIEW + BROWSABLE + DEFAULT filters takes it and the site's `assetlinks.json` names the app (`VERDICT` `ok`, `no-filter`, `no` or `fail`, and `PACKAGE`); verdicts are kept in `<folder>`. Exits 0 ok, 4 no filter, 5 the site does not name the app, 6 the site could not be asked |
| `--verify-apk <file>` | Print an app file's package and whether its signature verifies and Google signed it (`PACKAGE`, `VERIFIED`, `REASON`, `SCHEME`, `LINEAGE`, `GOOGLE` lines), its native code's ABIs, minSdkVersion, targetSdkVersion and version (`ABIS`, `MINSDK`, `TARGETSDK`, `VERSIONCODE`, `VERSIONNAME`) and the newest API level Win.apk presents (`SDK`), as the Google services setup asks |

Exit codes: 0 done, 2 wrong arguments, 3 when `--install-only` finds the app
running, or the install is refused as Android refuses it (its reason in the log). `--gms` exits 0 done, 1 error (an `ERROR` line on standard output),
2 cancelled or wrong arguments. `--verify-apk` exits 0 signed by Google, 4
signed by another key, 3 the signature does not verify, 1 not an app.

Environment variables the launcher and the runtime read:

| Variable | Effect |
|---|---|
| `WINAPK_PHONE_SIZE=412x915` | The phone size in dp. The launcher sets it from the App window size setting; a direct run of `winapk-runtime` takes it from here |
| `WINAPK_AOT_CLANG=<path to clang.exe>` | The compiler for ARM translation |
| `WINAPK_PROXY=socks5://host:port` | A SOCKS proxy for the push (Firebase Cloud Messaging) connection |
| `WINAPK_NFC_READERS=name;name` | Card readers to use as NFC besides the contactless ones Win.apk knows, contact readers too: part of each reader's name as Windows lists it |
| `WINAPK_HEADLESS=1` | Run without a window, for tests |
| `WINAPK_HEADLESS_FRAME=frame.bmp` | Save the last frame the app drew |
| `WINAPK_HEADLESS_EXIT_AFTER_FRAMES=30` | Exit that many frames after the first |

There are no switches that change how Win.apk behaves: what the runtime reads
from its environment carries a setting from the launcher, serves a test, or
turns on a log. [`windows/README.md`](../windows/README.md#environment-variables)
lists every one.

### Command-line flags for Chromium-based apps

Chrome and other apps built on Chromium read their command-line flags from a
file, as they do on a phone. Every build reads `/data/local/<name>-command-line`
(Chrome's is `chrome-command-line`), a folder only root can write on a phone.
The other spelling, under `/data/local/tmp`, is read only by a debuggable
build or by the app set as the debug app with USB debugging on, and Win.apk
reports neither. Win.apk's `/data/local` is a folder you own, so here you are
root: put the file in `%LOCALAPPDATA%\Win.apk\android\data\local\` and start
the app again.

```bat
mkdir "%LOCALAPPDATA%\Win.apk\android\data\local"
echo chrome --single-process> "%LOCALAPPDATA%\Win.apk\android\data\local\chrome-command-line"
```

The first word is the program's name and is ignored; the rest are Chromium
switches. Chrome writes the flags it read to its log
(`cr_CommandLine: COMMAND-LINE FLAGS: [...] (from /data/local/chrome-command-line)`).
The file is the device's, as on a phone: every app that reads that name sees
it (Chrome's stable, beta, dev and canary builds all read
`chrome-command-line`). Delete the file to go back.

`--single-process` runs Chrome's renderer, GPU and utility code inside the
browser's own process. Without it Chrome starts them as services declared
`android:isolatedProcess`, each of which needs a process of its own, which
Win.apk does not start yet.

## Troubleshooting

Common problems, what the lines of a log mean, and how to report a problem
are on their own page: [Troubleshooting](troubleshooting.md).
