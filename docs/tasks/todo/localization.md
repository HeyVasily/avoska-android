---
title: Localize the app
priority: P2
assignee: agent
depends_on: []
touches:
  - app/src/main/res/
  - app/src/main/java/app/avoska/ui/
---

## Goal
The app shows every screen, notification and message in the languages the operator chooses, following the system language. English is the default.

## Steps
- [ ] Ask the operator which languages to add.
- [ ] Every user-visible string comes from `strings.xml`, including notifications, errors and plurals.
- [ ] A `values-<language>/strings.xml` for each chosen language covers every string; Android Lint `MissingTranslation` is an error.
- [ ] Dates, sizes and counts use the locale's formats and plural rules.
- [ ] Compose screenshot tests capture the main screens in every language and both themes.

## Done

## Next
Deferred until after the Google Play release, or until the operator decides otherwise. Then ask the operator which languages to add, and inventory the user-visible text that is not yet in resources.
