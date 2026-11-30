<!--
One topic per pull request. CONTRIBUTING.md has the rules; the short version:
behave like Android, no app-specific code, Windows code in windows/, and a
runtime/ change is listed in windows/README.md. Fix where the problem is and
keep the structure; for a new feature or a large change, open an issue first.
-->

## What

<!-- What changes, in a few sentences. Link the issue it fixes: Fixes #123. For a new feature, the issue where it was discussed. -->

## Why

<!-- The problem, and why this is the right fix (what AOSP does, what the app expects). -->

## How it was tested

<!--
Which apps you ran it on and what you saw. For anything visible, a screenshot
before and after (Hebrew too, when the change touches the library). For a
runtime change, the app and version, and the lines of last-run.log that show
the fix working.
-->

- Apps tested:
- Screenshot:

## AI use (optional)

<!-- Which tool, and for what (for example: "Claude Code wrote the first draft; I ran it on WhatsApp and rewrote the
shim part"). See "Using AI tools" in CONTRIBUTING.md. -->

## Checklist

- [ ] I built this change and ran what it touches
- [ ] It changes only what the fix needs (no unrelated refactoring, renaming or reformatting)
- [ ] CI (`ci.yml`) is green
- [ ] New user-visible strings in the launcher have a Hebrew entry in `tr()`
- [ ] A change under `runtime/` is listed in `windows/README.md`
- [ ] `windows/package/RELEASE_NOTES.md` mentions it, if a user would notice it
