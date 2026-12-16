# Plinthscapes Keyboard changes

## 0.5.0 (16 Dec 2026) - self-learning phases A and B (owner chose "Build A and B", 23:15 IST)
- Typing journal (learning/TypingJournal.kt, JournalStore.kt): every committed word with up to 3 words of context,
  typed letters, method (typed/picked/autocorrected/swiped), the top 8 suggestions with their scores, undo and delete
  events. Monthly AES-GCM files under the Android Keystore key, kept forever. Never recorded: password and
  incognito fields, banking/payment apps (JournalPrivacy.neverRecord); digit runs of 4+ are masked as "#".
  Switch: Settings > Text correction > Pause typing journal. The memory is rebuilt from the journal if its file is damaged.
- Old words go to an archive instead of being deleted at 30,000 words, and come back with their history.
- Kneser-Ney word statistics with up to 4-word context.
- "How it's doing" in My typing: weekly keystrokes saved, suggestion taken, first suggestion right,
  autocorrect undone, swipe first right; journal size; nightly log; Undo last tuning.
- Nightly care (on charge, at most once a day): self-tuning of ranking and swipe weights by replaying the journal,
  adopted only if the last 2 weeks (held out) improve; automatic rollback if a change does worse over 7 days.
  Waits for 500 + 200 words with suggestions before the first change.
- Nightly backup to a chosen folder (e.g. a Syncthing folder), password-locked .pskb incl. journal;
  keeps the 30 newest daily copies and one per month for 12 months. Backup format v2 (reads v1).
- Tamil script suggestions REMOVED (owner, 16 Dec 23:16 IST); Tanglish words keep being learned in Latin letters.
- Shorter keyboard on large screens such as the Galaxy Z Fold inner screen (default 228dp portrait / 232dp landscape,
  max 38% of screen height); owner reported it too big (16 Dec 23:26 IST).
- versionCode 4. Tests: 221 run (9 new in SelfLearningTest), only HeliBoard's 7 known failures.

## 0.3.0 (16 Dec 2026) - Draft
- Construction word pack (com.plinthscapes.keyboard.words.WordPack, ~300 words: M-sand, shuttering, CMDA, BOQ...):
  offered as completions and swipeable from day one.
- Saved snippets: Settings > Text correction > Saved snippets ("gst = ..." one per line); typing gst= offers the text.
- Password-locked backup and restore of the learned memory, snippets and Tamil picks
  (PBKDF2-HMAC-SHA256 200k rounds + AES-256-GCM, .pskb file), for a new phone or a reinstall with a new key.
- Tanglish to Tamil script: rule-based phonetic converter (com.plinthscapes.keyboard.tamil.Tanglish) offered for
  words that are not English dictionary words; the Tamil word picked for a spelling is remembered. Switch in Text correction.
- versionCode 3. Tests: 215 run, only HeliBoard's 7 known failures.

## 0.2.0 (16 Dec 2026) - Draft test build, not yet installed
- Built-in swipe (glide) typing without Google's closed library: new pure-Kotlin decoder
  (com.plinthscapes.keyboard.glide.GlideDecoder, method of Desticourt / FlorisBoard, Apache-2.0) fed by the
  main dictionary (top 60,000 words) and the personal memory; personal memory also re-ranks swipe results.
  Offline check with a 59,000-word English list: first pick right 95-97%, right word in the top 3 100%, ~1 ms per swipe.
- Smart answers after "=": calculator (+ - * / x × ÷, brackets, %), Indian grouping and amounts in words
  (lakh/crore, "Rupees ... Only"), land and length units (sq.ft, sq.m, cent, ground, acre, ft, m, mm,
  feet-inches), today= / tomorrow= / now=. Switch in Text correction.
- "My typing" screen in Text correction: learned words, most used first, with Forget per word.
- Number row on by default.
- versionCode 2. Tests: 209 run, only HeliBoard's 7 known failures (network XLinkTest x5, 2 *Fails tests).

## 0.1.0 (16 Dec 2026) - Draft, not yet installed
- Based on HeliBoard 4.2 (commit 0c60dff).
- New app id com.plinthscapes.keyboard, name, icon colours.
- Encrypted personal learning memory (phase 1) with settings switch and "Forget everything learned".
- 14 unit tests.
