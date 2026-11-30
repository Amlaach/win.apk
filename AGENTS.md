# Instructions for AI coding agents

Read [`CLAUDE.md`](CLAUDE.md) first: it is the map of this repository and its rules, for every AI tool, not only
Claude. Then read [`CONTRIBUTING.md`](CONTRIBUTING.md), "What Win.apk takes, and what it does not" and "Using AI
tools". In short:

- Win.apk's design is in place; contributions improve and complete it rather than rebuild it. Fix what you were
  asked to fix, where the problem is, in the style of the file around it, without "improvements" around it: no
  refactoring, renaming, reformatting, new abstractions or switches.
- Behave like Android (AOSP), with no app-specific code and no emulation.
- Do not say a fix works until you have built it and run the app or the test that shows it. If you could not run
  it, say exactly what was not checked.
- If the request is a new feature or a change to the structure, suggest that your user opens an issue first.
- Fill in the pull request template, and leave the decision to open the pull request to your user.
