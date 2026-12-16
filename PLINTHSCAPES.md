# Plinthscapes Keyboard

A private Android keyboard for P. B. Vishruth (Plinthscapes, Chennai) that learns how he types.
It is a fork of [HeliBoard](https://github.com/HeliBorg/HeliBoard) 4.2 (GPL-3.0), which is a fork of
OpenBoard and the AOSP keyboard. Everything stays on the phone: the app has no internet permission.

Plan and decisions: office repo `vishruth04/plinthscapes-os`, `projects/plinthscapes-keyboard/PLAN-2026-12-16.md`.

## What we added (version 0.1.0, phase 0 and 1, 16 Dec 2026)

| Part | File | What it does |
|---|---|---|
| Learning memory | `app/src/main/java/com/plinthscapes/keyboard/learning/PersonalMemory.kt` | Words, 2-word and 3-word sequences, picks, undone autocorrections, per app kind (chat, email, Plinthscapes apps, other). Each strength halves after 60 days unused (rejections after 30). Statistics only, never whole messages. |
| Encrypted file | `.../learning/MemoryStore.kt` | AES-256-GCM, key made inside the Android Keystore (cannot leave the phone). Read only after the phone's first unlock. |
| Shared instance | `.../learning/PlinthscapesLearning.kt` | Loads in the background, saves 20 s after changes and when typing ends. |
| Suggestions | `app/src/main/java/helium314/keyboard/latin/MemorySuggestions.kt` | Re-ranks HeliBoard's suggestions with the memory and adds learned words and next words. |
| Hooks | `DictionaryFacilitatorImpl.kt`, `InputLogic.java` (revertCommit), `StatsUtils.java`, `SettingsValues.java` | Learn on each committed word; extra weight for tapped suggestions; undoing an autocorrection penalises it for that typed word; backspace right after a word undoes its learning. |
| Settings | `settings/screens/TextCorrectionScreen.kt` | Text correction > "Learn from my typing (Plinthscapes memory)" and "Forget everything learned". |
| Tests | `app/src/test/java/com/plinthscapes/keyboard/learning/PersonalMemoryTest.kt` | 14 tests (learning, context, fading, undo, blocking, filters, save/load, size limits, speed). |

Privacy rules: no learning in incognito mode, password fields, email-address/link fields, or when the app sets
`IME_FLAG_NO_PERSONALIZED_LEARNING`. Numbers, links, emails and single letters are never learned.
The memory works only while HeliBoard's "Personalized suggestions" is on.

Rename: app id `com.plinthscapes.keyboard` (installs beside Gboard and HeliBoard), name "Plinthscapes Keyboard",
navy/cyan launcher icon, minSdk 23. Package names inside the code stay `helium314.keyboard.*` so upstream fixes can be merged.

## Build

- Unit tests: `./gradlew :app:testDebugUnitTest --tests 'com.plinthscapes.*'`
- APK: `./gradlew :app:assembleRelease`, then sign with the Plinthscapes Keyboard key (kept on the owner's laptop,
  never in this repo). Install with `adb install -r`.
- Needs Android SDK platform 37, build-tools 37.0.0, NDK 28.0.13004108, CMake 3.22.1.

## Licence

GPL-3.0-only, like HeliBoard (see LICENSE). Parts from AOSP are Apache-2.0. If the app is ever given to anyone else,
they must also be offered this source code.
