# Contributing to Win.apk

[עברית](CONTRIBUTING.he.md)

Thanks for helping. The three ways in: report how an app runs, add what you
learned to [`docs/APPS.md`](docs/APPS.md), or send code. If Win.apk is useful
to you, a star on the repository helps other people find it.

- [What Win.apk takes, and what it does not](#what-winapk-takes-and-what-it-does-not)
- [Report a problem](#report-a-problem)
- [Add an app to the list](#add-an-app-to-the-list)
- [Send code](#send-code)
- [Security problems](#security-problems)

## What Win.apk takes, and what it does not

Win.apk has one job: **an Android app installed on Windows runs as it does
on an Android phone, and feels like a Windows program.** A contribution is
judged by one question: does it bring that closer? A good idea that does not
is still closed, with the reason, so the project stays small enough to
maintain. Read this before you start; it saves your time more than ours.

**Welcome:**

- **A fix for an app that misbehaves**, in the framework, the shim, the
  translator or the host, so that every app gets Android's behaviour. With
  the app and version you ran it on and the log lines that show the fix.
- **An Android API that is missing or answers differently from AOSP**, made
  to behave like AOSP's.
- **Windows integration of something Android already has:** windows, input,
  notifications, files and sharing, the clipboard, Bluetooth, Wi-Fi, the
  camera, sound, printing. The app asks through the Android API; Win.apk
  answers with Windows.
- **Speed, memory and stability**, with a measurement before and after.
- **Tests**, compatibility reports and rows in [`docs/APPS.md`](docs/APPS.md),
  documentation, and the Hebrew side of a text.

**Ask first, in an issue:** a new feature in the library or the installer, a
new setting, a new dependency or tool, a change to the build or CI, and any
change of more than a few hundred lines. Say what you plan and wait for a
yes; a pull request that arrives first may be closed and the issue opened
for it.

**Not taken** (closed with a short note, whatever its quality):

- **Anything that is not running Android apps.** Win.apk is not a general
  Windows utility, a browser, a store of its own, an assistant or a chat
  bot, a game launcher, a phone link, or a place for a side project, however
  useful. Build it as a separate project; an Android app that does it is
  welcome to run on Win.apk.
- **App-specific code:** a branch on a package name, an offset that fits one
  build of one app, a patch to an app's own code.
- **Emulation or virtualization** of Android or Linux (see
  [How the code is meant to work](#how-the-code-is-meant-to-work)).
- **Defeating protection:** licence checks, copy protection, Play Integrity
  or other attestation, account or payment security, or getting apps you do
  not have the right to use. See [Out of scope](#out-of-scope).
- **Telemetry, analytics, ads**, or a call to a third-party service that the
  user did not ask for.
- **Changes nobody ran.** A pull request whose author did not build it and
  run what it touches. Tools, AI ones included, are fine to use; the person
  who opens the pull request has built it, run it, can explain every line,
  and answers the review.
- **Churn:** reformatting, renaming, moving files or rewriting working code
  in another style, a translation of the code into another language or
  framework, or a large refactor with no bug or feature behind it.

## Report a problem

When an app fails to install or start, **Report a problem** in the window
that says so (or on the app's details page, for a problem inside the app)
opens the "An app does not work" form with the versions filled in, the lines
of the log that say what failed (with the Windows user name, e-mail addresses
and phone numbers taken out), and the logs folder with the app's log
selected; nothing is sent until you post it, so look the lines over first.
Otherwise, [open an issue](../../issues/new/choose): the form asks only what
goes wrong, and a blank issue is fine too. Hebrew is fine. What helps most,
when you have it:

1. **Versions.** Win.apk (Settings > About), Windows, the app and its version,
   and where the APK came from (the Store, f-droid.org, an `.apkm` from
   somewhere else). The same app from two sources can be two different
   builds.
2. **Steps to reproduce.** Numbered, from a fresh start: how you installed
   the app, what you clicked, what you typed, whether it happens every time.
   Try once more after installing the app again (open its file or drag it
   onto the library), to rule out a broken install.
3. **A screenshot** of the app at the point it goes wrong (Win+Shift+S), or
   a short recording for anything that moves or flickers. For a layout or
   text problem the screenshot is the report.
4. **The log**, attached whole: `%LOCALAPPDATA%\Win.apk\logs\last-run.log`
   for a run, `install-<app>.log` for an install. The app's details page
   (**Troubleshooting > Show log**) or Ctrl+L opens them, and **Copy** puts
   one on the clipboard. Look it over first; it can contain file names and
   the app's own output.

[Troubleshooting](docs/troubleshooting.md#reading-the-log) explains the
common log lines. Before opening an issue, look through
[`docs/APPS.md`](docs/APPS.md) and the open issues for the same app, and add
to an existing issue rather than opening a second one. One app or one problem
per issue.

## Add an app to the list

[`docs/APPS.md`](docs/APPS.md) is the list of apps people have tried, how
they run, and the problems already known. Anyone can add a row: the app, its
version and package name, where it came from, what works and what does not,
the date, and the issue number if there is one. A row needs a real run of
that version, not a guess. Send it as a pull request, or put it in an issue
and it will be copied over.

## Send code

### Before you start

- Read [`windows/README.md`](windows/README.md) and get a build running.
  [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md) explains how the pieces fit
  and [`CLAUDE.md`](CLAUDE.md) is the map of the repository.
- Look for an open issue or pull request on the same thing. For a large
  change, open an issue first and say what you plan.

### The pull request

1. Branch from `main`, one topic per branch. A bug fix and a refactor are two
   pull requests.
2. Commit messages are in English and say **why** the change was made. The
   first line is a short summary (`Shim: malloc_usable_size`, `Launcher: open
   apps in landscape`); the body has the reasoning and, for a framework
   change, what AOSP does.
3. Open the pull request against `main`. The template asks what changed, why,
   and how it was tested: the apps you ran it on, a screenshot for anything
   visible (in Hebrew too when it touches the library), and for a runtime
   change the log lines that show the fix. Link the issue (`Fixes #123`).
4. CI must be green: `ci.yml` builds everything with clang on Windows, then
   runs the tests, the headless boot and a smoke test of ten apps side by
   side and packages the result. Before a broad change to the framework or
   the shim, run the whole corpus too: Actions > CI > Run workflow on your
   branch. Add a test where there is a place for one
   (`windows/test/`).
5. Reviews happen on the pull request. Keep follow-up fixes as new commits
   until it is approved; it is merged with rebase.

### How the code is meant to work

- **Behave like Android.** Framework classes under `runtime/java/android/...`
  mirror AOSP's public API and observable behaviour. Check the AOSP source
  for the same class before changing one.
- **No app-specific code.** No branches on a package name, no offsets that
  only fit one app's binary. Fix the framework, shim or host so every app
  gets the right behaviour.
- **No emulation or virtualization.** Java runs on HotSpot, x86_64 native
  code runs as is, and the bridge is at the Bionic libc ABI, not at Linux
  syscalls.
- **Windows code lives in `windows/`.** Change `runtime/` only where Windows
  needs a hook, and list the change in `windows/README.md` under "Changes to
  the upstream tree".
- **Every string the user sees is translated.** In the launcher, text goes
  through `tr()` or `fmt()` with a Hebrew entry in the table; the installer
  has an English and a Hebrew side.
- **License-clean dependencies.** BSD, MIT, Apache-2.0 and similar.
- **Comments explain why.** For ABI work, put the Bionic and Windows layouts
  side by side above a shim.
- **Style:** C++17, clang only, 120 columns, matching the file around you.

### Documentation

A change is done when the documents that describe it are updated in the same
pull request:

| Document | What it covers |
|---|---|
| [`README.md`](README.md), [`README.he.md`](README.he.md) | The front page, in English and Hebrew: what Win.apk is, how it differs from an emulator, install, credits |
| [`docs/APPS.md`](docs/APPS.md) | Compatibility: the one table of what works, partly works and is missing; the sweep; apps people tried |
| [`docs/getting-started.md`](docs/getting-started.md), [`faq.md`](docs/faq.md), [`how-it-works.md`](docs/how-it-works.md) | Requirements and installing; common questions; Win.apk explained for users |
| [`docs/arm-apps.md`](docs/arm-apps.md), [`google-services.md`](docs/google-services.md), [`troubleshooting.md`](docs/troubleshooting.md) | Which build of an app to install and the ARM translation; the Google account and Google services; problems, logs and reporting |
| [`docs/he/`](docs/he/) | The Hebrew versions of getting started, Google services, troubleshooting and the FAQ |
| [`docs/USER_GUIDE.md`](docs/USER_GUIDE.md) | Every screen and setting: installing, the Store, settings, permissions, logs, the command line |
| [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md) | How the layers work, an install and a run step by step, the data on disk |
| [`windows/README.md`](windows/README.md) | Building, running and testing; every change made under `runtime/` |
| [`windows/PORTING.md`](windows/PORTING.md) | Design decisions, findings, known gaps and the milestone plan |
| [`windows/package/RELEASE_NOTES.md`](windows/package/RELEASE_NOTES.md), [`README.txt`](windows/package/README.txt) | The short release notes, and the read-me shipped in the package |
| [`THIRD_PARTY_NOTICES.txt`](THIRD_PARTY_NOTICES.txt) | Every third-party component Win.apk ships, with its licence |
| [`CLAUDE.md`](CLAUDE.md) | The map of the repository and its conventions, for people and for AI assistants |

Write for the reader who was not there: say what a thing does and why, in
plain sentences, and keep the Hebrew side of a user-facing text in step with
the English. Every claim in the documents must match the code.

### Out of scope

Pull requests that defeat license checks or copy protection, forge Play
Integrity or other attestation tokens, bypass account or payment security, or
help obtain apps you do not have the right to use will be closed. (The
built-in Google layer asks Google for real licence answers for the signed-in
account; [docs/google-services.md](docs/google-services.md#how-the-built-in-stand-ins-present-themselves)
says what it presents to do so.)

## Security problems

See [`SECURITY.md`](SECURITY.md). Please do not open a public issue for those.
