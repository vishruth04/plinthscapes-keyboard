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

## Added in version 0.2.0 (16 Dec 2026)
- **Swipe typing built in.** HeliBoard normally needs Google's closed gesture library for swiping. When that
  library is not installed, our own decoder is used instead (`com/plinthscapes/keyboard/glide/GlideDecoder.kt`,
  hooked in `helium314/keyboard/latin/GlideTyping.kt` and `DictionaryFacilitatorImpl.getSuggestionResults`).
  Words come from the main dictionary (top 60,000, read once in the background through the new
  `Dictionary.forEachWord`) plus the words you use; your memory boosts the words you swipe often.
- **Smart answers after "="** (`com/plinthscapes/keyboard/chips/SmartChips.kt`, shown by
  `helium314/keyboard/latin/SmartChipSuggestions.kt`, wired in `InputLogic`): `1250*12=`, `50000*18%=`,
  `100000+18%=`, `159300=` (1,59,300 / Rupees One Lakh ... Only / 1.59 lakh), `1200 sqft=`, `2 grounds=`,
  `5 cents=`, `12 ft=`, `today=`, `now=`. Tamil Nadu units: 1 cent = 435.6 sq.ft, 1 ground = 2,400 sq.ft.
  Nothing adds GST unless you type the %.
- **My typing** (Settings > Text correction): learned words with a Forget button each.
- Number row on by default.

## Added in version 0.3.0 (16 Dec 2026)
- **Construction word pack** (`com/plinthscapes/keyboard/words/WordPack.kt`), used by `MemorySuggestions.addExtras` and swipe.
- **Saved snippets**: `name = text` lines in Text correction > Saved snippets; `name=` offers the text (SmartChips).
- **Backup / restore** (`learning/PlinthscapesBackup.kt`): password-locked `.pskb` file with memory and snippets (0.5.0: also the typing journal).
- ~~Tanglish to Tamil~~ (removed in 0.5.0 at the owner's request; Tanglish words are still learned in Latin letters).

## Added in version 0.5.0 (16 Dec 2026)
- Self-learning phases A and B: encrypted typing journal kept forever, word archive, Kneser-Ney 4-word context,
  "How it's doing" measures, nightly self-tuning with a 2-week check and rollback, nightly backup folder.
- Tamil script removed (Tanglish kept). Shorter keyboard on the Fold inner screen and tablets.
- Master plan: office repo projects/plinthscapes-keyboard/SELF-LEARNING-PLAN-2026-12-16.md. See CHANGELOG-PLINTHSCAPES.md.

## Added in version 0.7.0 (17 Dec 2026)
- All 11 fixes and 4 upgrades from the deep review; see CHANGELOG-PLINTHSCAPES.md.
- Replay test bench on real data: make a password backup on the phone, then
  `PSKB_FILE=/path/file.pskb PSKB_PASSWORD=... ./gradlew :app:testDebugUnitTest --tests '*Version07Test*' -i`.
- Tanglish word list: `app/src/main/resources/com/plinthscapes/keyboard/words/tanglish.txt` (built by hand + Dakshina,
  CC BY-SA 4.0, https://github.com/google-research-datasets/dakshina; hand list in tools/colloquial_tanglish.txt).

## Added in version 0.7.1 (17 Dec 2026)
- Fixes from ChatGPT's line-by-line review (crash-safe saving, journal repair, safe restore, streaming backups, privacy
  gaps, tuning evidence, swipe/chip bugs, Android auto-backup off). See CHANGELOG-PLINTHSCAPES.md and
  docs/reviews/review-response-0.7.1.md.

## Added in version 0.8.0 (18 Dec 2026)
- My typing stats screen (most used words, lately, phrases, per kind of app, words per day chart, week by week).
- Learns where your thumbs land (personal tap model per screen size), clipboard guard for OTPs/cards/private clips,
  "site update" offered for "siteupdate". Code: learning/TapModel.kt + keyboard/PersonalTaps.kt, learning/ClipGuard.kt,
  PersonalMemory.wordStats/topPhrases/summary/splitMissingSpace, settings/screens/MyTypingScreen.kt. Tests: Version08Test.

## Build

- Unit tests: `./gradlew :app:testDebugUnitTest --tests 'com.plinthscapes.*'`
- APK: `./gradlew :app:assembleRelease`, then sign with the Plinthscapes Keyboard key (kept on the owner's laptop,
  never in this repo). Install with `adb install -r`.
- Needs Android SDK platform 37, build-tools 37.0.0, NDK 28.0.13004108, CMake 3.22.1.

## Licence

GPL-3.0-only, like HeliBoard (see LICENSE). Parts from AOSP are Apache-2.0. If the app is ever given to anyone else,
they must also be offered this source code.
