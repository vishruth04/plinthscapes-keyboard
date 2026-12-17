# Response to ChatGPT's line-by-line review of 0.7.0 (17 Dec 2026)

Review: `docs/reviews/chatgpt-review-keyboard-0.7.0.md` (Codex, read-only, commit f14213c, owner asked 14:22 IST).
Each finding was checked against the real code before anything was changed. Fixed in 0.7.1 (versionCode 6).

| ID | ChatGPT's severity | Verdict after checking the code | What 0.7.1 does |
|---|---|---|---|
| KB-01 | Critical | **Real.** Memory file and mark file were separate; a crash between them, a word in the same second, a word learned during the save, or a clock change could count a word twice or skip it. Effect: a few words' counts off by one after a crash, not lost data. | Running event numbers; the memory file (format 3) stores the last number it includes, taken under the same lock. Replay is exact. ChatGPT's "turn learning off" stopgap was not needed. |
| KB-02 | Critical | **Real** (needs a crash or power cut mid-write): a half-written chunk hid every later chunk of that month. | Tail check before each append; torn piece moved to `.recovery-*`; failed appends cut back. |
| KB-03 | Critical | **Real and the most serious:** if the memory file could not be opened (e.g. the phone's key not ready), an empty or partial memory could later overwrite it. Also: a missing memory file ignored the journal. | Copy kept; rebuild from journal; otherwise learning stays off, nothing overwritten, retries, settings show it. After a full day of failing with nothing to rebuild from, starts fresh (copy kept). |
| KB-04 | Critical | **Real.** Restore replaced the memory before the journal import finished, could replace a month with an older copy (losing newer journal days), and said "restored" before saving. | Background restore: journal months merged (nothing on the phone lost), memory swapped only after the whole file checks out, then saved, then the message. ChatGPT's "disable restore" stopgap not needed. |
| KB-05 | Critical | **Real** (ordering + leftovers): swipe cache, Tanglish spellings, tuning and autocorrect offset survived "Forget everything". | Ordered on the saving thread, learning paused, everything reset, failure reported; text says backups are not deleted. |
| KB-06 | Critical | **Real.** HeliBoard's own history (and personal dictionary if opted in) still learned in banking/never-learn apps. | Blocked at the entry point for both. (Emoji "recents" are not typing and were left alone.) |
| KB-07 | Critical | **Real but narrow:** an incognito field's offer could be attached to a word in the next normal field within 20 s. | Offer kept only where the journal may record; cleared at every new field. |
| KB-08 | High | **Mostly real:** autocorrect's internal look-up and the spell checker could overwrite "what was on offer"; a stale swipe could claim a typed word; phrase picks looked typed. Google's swipe library is not used here (no effect). | Only the strip's own query counts; typing after a swipe ends it; phrase picks journaled as picked. |
| KB-09 | High | **Real but rare** (stats file write failing after a good journal write repeated the batch). | Separated; event numbers make repeats harmless anyway. |
| KB-10 | Medium | **Real** (maths): with faded counts the next-word probabilities could add up to more than 1. Affects ranking slightly, not data. | Exact back-off mass; test checks the sum is 1 (also after pruning). |
| KB-11 | High | **Partly real.** Real: tuning multiplied negative scores (keyboard divides), counted undone autocorrections as right, could adopt on a tiny gain, rollback had no adoption time, undo restored only ranking. Overstated: leaving out words the strip never offered does not bias the comparison between settings (it only makes the shown % look higher); starting the 90-day replay from an empty memory is a known trade-off. | Fixed all the real parts (sign test, weekly limit, adoption-time rollback, full undo). Tuning was **not** switched off as ChatGPT suggested: with these checks it only changes settings on clear evidence. |
| KB-12 | High | **Real for later years** (today the journal is small): backups held the whole history in memory several times over. | Backup format 3, written and read piece by piece. |
| KB-13 | High | **Real:** manual backup/restore did the 200,000-round password work and file writing on the screen thread. | Background thread; message when actually done; password wiped on cancel. |
| KB-14 | Critical | **Real.** `allowBackup=true` (inherited from HeliBoard) let Android/Google/Samsung backups copy app data, including snippets. | Off, with exclusion rules for cloud backup and phone transfer. |
| KB-15 | Medium | **Real:** "-5*2=" gave 10. | Fixed; "Room-12*3" still reads 12; "Rs.159…" unaffected. |
| KB-16 | High | **Real but needs bad timing:** a chip tapped after the cursor moved could delete the wrong text. | Re-checked against the text at the cursor before deleting; otherwise nothing happens. |
| KB-17 | High | **Real:** a blocked word could still come out of swipe. | Hard filter; swipe list rebuilt at once on block/forget. |
| KB-18 | Medium | **Real:** Tanglish switch did not affect swipe. | Swipe word list depends on the switch. |
| KB-19 | Medium | **Real:** stop requests ignored; a failed night waited a full day; journal saves waited behind the nightly work. | Own thread, stops on request, retry after 2 h, temporary backup file first. |
| KB-20 | Medium | **Mostly real:** one-off typos could be predicted next; delete did not undo app/capital counts; blocks not journaled; archive wording overstated. | All fixed; wording now says what the archive keeps. |

Other notes from the review that were checked:
- Mask covered only unbroken digit runs: grouped numbers (cards, accounts) are now masked too.
- Six-character backup passwords: minimum is now 8.
- Nightly backup deleted today's file before writing the new one: now writes a temporary file first.
- "Files may be in device-protected storage" (manifest flag): not changed in 0.7.1. The files are encrypted with the
  phone's Keystore-locked key either way and learning waits for the first unlock; to be confirmed on the phone with
  `dumpsys package` during install.
- Snippets are plain app settings on the phone (not in the encrypted memory); with Android backup off they no longer
  leave the phone except inside the password-locked backup.
- What ChatGPT found correct (no INTERNET permission, AES-GCM with random IVs, PBKDF2, data key wrapping, volatile
  publication, job constraints, Tanglish in Latin letters only) was left as is.

Tests: 249 run, only HeliBoard's 7 known failures (XLinkTest x5, two `*Fails` tests); 19 new in `Version071Test`.
