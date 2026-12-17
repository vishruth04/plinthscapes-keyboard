# Plinthscapes Keyboard changes

## 0.8.0 (18 Dec 2026) - typing stats, learns where your thumbs land, safer clipboard
Owner, 18 Dec 2026 00:56 IST: "do whatever changes are necessary from all our research and also add this functionality -
I can see a statistic of most used words or something". Research: Claude Doc "Keyboard: next improvements and upgrades".
- My typing stats (new screen; Settings main list and Text correction): words typed in total, different words learned,
  words this week, letters saved, time saved, where you type (chats/email/work/other), a bar chart of words per day for
  the last 14 days, and lists: Most used (all time), Lately (these weeks), Phrases (2 and 3 words), In chats / In email /
  In work apps, and Week by week with labelled columns plus the self-tuning log. Search any word. "Stop suggesting" on
  each word. Words per day are filled from the journal's last three months the first time.
- Learn where my thumbs land (R1, on by default, can be switched off): a personal tap model like Gboard's spatial model
  personalization. Keeps the average tap offset for 8 areas of the keyboard (4 rows x left/right), separately for each
  keyboard size (Fold outer, inner, landscape). Learns only from words kept exactly as tapped, never in password fields,
  incognito or never-learn apps. Starts after 30 taps in an area, full effect at 150; capped at a quarter key across and
  a fifth of a key up/down; only ever moves a tap between letter keys (never onto space, shift, delete). Stores 16
  numbers per keyboard size (taps.v1.txt), no letters or words; cleared by "Forget everything"; not in backups.
- Clipboard guard (R3): copied OTPs/PINs (4-8 digits), OTP messages, card numbers (Luhn-checked), 11-19 digit account /
  Aadhaar-like numbers and anything the app marked private (e.g. password managers) are no longer saved in clipboard
  history (HeliBoard saved them before). Pasting and the one-time paste suggestion still work. Phone numbers are kept.
- Missing space (R4): two known words typed together ("siteupdate") get "site update" in the strip; never applied
  automatically (no autocorrection), only when both halves are words you have typed 3+ times and the whole is not.
- Not done (need the owner's go): neural swipe trial (U5), small personal AI model (U6), mini PC training (U7).

## 0.7.1 (17 Dec 2026) - fixes from ChatGPT's line-by-line review (owner asked for the review and fixes, 14:22 IST)
Review: docs/reviews/chatgpt-review-keyboard-0.7.0.md (Codex, read-only, on commit f14213c). What held up and what
was done for each finding: docs/reviews/review-response-0.7.1.md.
- KB-01 Crash-safe saving: every journal event has a running number; the memory file (format 3) stores the number of
  the last event it includes, taken under the same lock as the memory. At start exactly the later events are learned
  again (no double counting, nothing skipped, clock changes do not matter). 0.7.0/0.5 files are still read.
- KB-02 A half-written journal chunk is moved aside (".recovery-*") before the next append, so later chunks stay readable;
  a failed multi-month append is cut back. KB-09 statistics are saved separately (a stats error never repeats a batch).
- KB-03 If the memory file cannot be opened, a copy is kept and the memory is rebuilt from the journal; if that is not
  possible, learning stays off (typing still works), nothing is overwritten, it retries every 5 minutes, and settings
  show the problem. A memory file missing while the journal exists is rebuilt from the journal.
- KB-04/12/13 Backups (version 3) are written and read piece by piece (256 KB authenticated frames; cut, reordered or
  tampered files are refused). Restore runs in the background, merges the backup's journal into the phone's (nothing on
  the phone is lost), replaces the memory only after the whole file was read correctly, then re-learns what was typed
  after the backup. Manual backup also runs in the background. Passwords: at least 8 characters.
- KB-05 "Forget everything" runs in order on the saving thread, pauses learning meanwhile, also resets tuning,
  autocorrect offset, swipe cache, Tanglish spellings and statistics, reports failure, and says backups are not deleted.
- KB-06 Nothing is learned in never-learn/banking apps by HeliBoard's own history or personal dictionary either.
- KB-07/08 What was on offer is only kept where the journal may record, only from the keyboard's own strip query
  (not autocorrect's internal look-ups or the spell checker), and is cleared in every new field; typing after a swipe
  ends that swipe; a tapped two-word phrase is journaled as picked.
- KB-11 Tuning: undone autocorrections count as the typed word; scores are adjusted exactly like the keyboard does
  (negative scores divided); a new setting must win clearly (sign test, ~95%); at most one change a week; rollback
  only judges words typed after the change; "Undo last tuning" restores ranking, swipe weights and autocorrect together.
- KB-10 Kneser-Ney back-off uses the mass the discount really took away, so probabilities add up to 1.
- KB-14 Android's automatic cloud backup and phone-to-phone transfer are off for this app (allowBackup=false plus
  exclusion rules); the password-locked backup is the only copy that leaves the phone.
- KB-15 Calculator keeps a leading minus or decimal point ("-5*2=", ".5*2="), not a hyphen inside a word; "X" works.
- KB-16 A chip is applied only if the text before the cursor still gives that same chip (never deletes other text).
- KB-17/18 Blocked words never come out of swipe; blocking/forgetting rebuilds the personal swipe list at once;
  turning Tanglish off removes its swipe words.
- KB-19 Nightly tuning and backup run on their own thread (the journal keeps saving every 20 s), stop when Android asks,
  and a failed night is retried after 2 hours instead of waiting a day. Nightly backup writes a temporary file first.
- KB-20 Next-word predictions need a known word (not a one-off typo); deleting a word right after typing also undoes its
  app and capital-letter counts; "Stop suggesting" (was "Forget") is journaled so a rebuild keeps it; wording fixed.
- Privacy mask also covers numbers written in groups ("4111 1111 ...", "12-34-56-78") and non-Latin digits.
- versionCode 6. Tests: 249 run (19 new in Version071Test), only HeliBoard's 7 known failures.

## 0.7.0 (17 Dec 2026) - faster, safer, smarter (owner chose "Build 0.6, 0.7 and Tanglish list", 10:47 IST)
From the deep review (office projects/plinthscapes-keyboard/REVIEW-AND-UPGRADE-PLAN-2026-12-17.md):
- F1 The full memory is saved at most every 15 min and when the keyboard closes (was every 20 s; a heavy year is ~11 MB).
  The journal is still saved every 20 s; words journaled after the last memory save are replayed at start (memory.mark.txt).
- F2 Indexes: next-word look-up 6.5 ms -> 0.05 ms, prefix look-up via a sorted key set (heavy-year test on a laptop).
- F3 Clean-up runs when the keyboard closes or at night, not while typing (safety net at 1.5x the limits).
- F4 A word that would replace what was typed gets at most a 2x boost (maxCorrectionBoost, tuned nightly).
- F5 Kneser-Ney back-off weight capped at 1; faded sequences swept weekly so type counts fade too.
- F6 The memory's own suggestions use the tuned weights and 4-word context.
- F7 Next-word predictions are journaled with what was offered (counted only when tapped).
- F8 Nightly tuning reads only the last 90 days (the forever journal stays on disk).
- F9 Nightly care also runs from Android's JobScheduler when charging and idle (NightlyJob), not only on keyboard close.
- F10 Fast random data key (datakey.v1, locked by the Keystore key) for memory (format 2) and journal; old files still read.
  Settings warn when the nightly backup is not set up.
- F11 "Never learn in these apps" list in settings (blocks learning and the journal); emails/UPI IDs masked as "@".
- U1 ReplayBench + test "bench on a backup file" (PSKB_FILE, PSKB_PASSWORD) to measure on real typing before installing.
- U2 Autocorrect self-tuning from the 2-week undo rate (offset -0.05..+0.15 on the user's own setting).
- U3 Two-word phrase predictions for strong habits (each step seen 3+ times and chosen over half the time).
- U4 Tanglish words (Latin letters only): 248 everyday chat words + 4,000 spellings from the Dakshina dataset
  (Google Research, CC BY-SA 4.0). Typed Tanglish words are never autocorrected into English; one completion offered;
  the user's own spelling wins (variants like vandhu/vanthu, irukku/iruku grouped). Chat words are swipeable. Switch in settings.
- versionCode 5. Tests: 230 run (9 new in Version07Test, 1 skipped without a backup file), only HeliBoard's 7 known failures.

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
