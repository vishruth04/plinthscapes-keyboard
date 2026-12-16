# Plinthscapes Keyboard: plan for learning that never stops and never loses data

Written 16 Dec 2026, after version 0.3.0 was installed on the owner's phone. Status: **Pending approval**.

> Main plan and owner decisions: office repo `projects/plinthscapes-keyboard/SELF-LEARNING-PLAN-2026-12-16.md` (Claude Doc https://claude.ai/artifact/N6KEHxL8juX9UNkonC6i5w). This file holds the code-level research notes behind it; where the two differ, the office plan and the owner's choices win.

Goal, in the owner's words: the keyboard's predictive data and its algorithm keep improving on their own, the data is never lost, and it can be reused later to improve other things.

## 1. Where 0.3.0 stands today

| Area | Today (0.3.0) | Risk or limit |
|---|---|---|
| Learning | Words, 2- and 3-word sequences, picks, and undone autocorrections, kept separately per app kind (`PersonalMemory.kt`) | Works well, but the scoring weights (0.25, 1.5, 0.2, 0.1 and so on) are fixed by hand. The keyboard never checks whether its guesses are getting better. |
| Forgetting | Each strength halves after 60 days unused (rejections after 30). Past 30,000 words or 120,000 sequences, the weakest are **deleted** (`prune`). | Old knowledge is thrown away for good. This is the opposite of "never lose data". |
| Storage | One file, encrypted with AES-256-GCM using a key held in the phone's Android Keystore (`MemoryStore.kt`) | That key can never leave the phone. A factory reset, a new phone, a phone repair that wipes it, or a reinstall makes the file unreadable for good. |
| Backup | Manual, password-locked `.pskb` file (`PlinthscapesBackup.kt`) | Only happens when someone remembers to make one. There is a single copy and no history of earlier versions. |
| Proof of progress | None | No one can see whether suggestions are actually improving. |

## 2. What the research says

- **Gboard** uses a small neural model (a CIFG-LSTM, about 1.4 MB after compression), trained across many phones with federated learning and differential privacy. Every phone only ever trains on its own data. ([Hard et al. 2018](https://arxiv.org/abs/1811.03604), [Xu et al. 2023](https://arxiv.org/abs/2305.18465), [new words, 2019](https://arxiv.org/abs/1903.10635)) We have one user, so federated learning brings nothing. The useful part is the shape: a general model, plus personal learning on the device, plus a check before any change goes live.
- **On-device personalisation** works best as a pre-trained general model that is fine-tuned on the phone with the user's own typing (DeepType, UbiComp 2019; Samsung's on-device LSTM, about 7 MB and 6.5 ms per guess, [COLING 2018](https://aclanthology.org/C18-2028/)). New personal words need their own handling ([2023](https://arxiv.org/abs/2305.03584)).
- **FUTO Keyboard** (open source, also built on AOSP LatinIME, like ours) runs a small transformer language model on the phone. It fine-tunes that model on what you type, **only while the phone is idle**, and can import and export the model as a GGUF file that llama.cpp reads. ([FUTO docs](https://docs.keyboard.futo.org/)) This is the closest existing example of the "fully self-improving" goal.
- **Measuring**: the standard keyboard measure is *keystroke savings*, the share of letters you didn't have to type because a suggestion was used. Commercial keyboards measure around 35 to 47%. Alongside it, track top-3 accuracy and how often a suggestion is ignored or undone. ([Google, keystroke savings](https://research.google.com/pubs/archive/41877.pdf))
- **Self-tuning n-gram models** normally adapt the *mixing weights* (how much to trust personal history against the general dictionary) by testing on recent held-out text, rather than rewriting every number ([Liu, Gales & Woodland](https://www1.se.cuhk.edu.hk/~xyliu/publications/journals/csl11-cntxlmia-preprn.pdf)).
- **Keystore danger**: data locked with a Keystore key cannot be read after a restore or a move to a new phone. Even Google's Tink library cannot recover it ([Tink #504](https://github.com/google/tink/issues/504)). So a separate, password-based copy is the only real safety net.
- **Automatic backup without internet**: the app can ask once for a folder with the Storage Access Framework, keep that permission permanently (`takePersistableUriPermission`), and write a backup there every night from a background job. No internet permission is needed. ([Android docs](https://developer.android.com/training/data-storage/shared/documents-files), [CommonsWare](https://commonsware.com/blog/2019/10/27/scoped-storage-stories-durable-access.html))

## 3. The design in one picture

```
 typing ──► Learning journal (append-only, nothing ever deleted)
                │
                ├─► Working memory (today's model; fading only affects ranking)
                │        │
                │        └─► Suggestions ──► outcome log (shown / picked / ignored / undone)
                │                                   │
                │      nightly, while charging:     ▼
                │      tune ──► test new settings on the last 7 days ──► keep only if better
                │
                └─► Nightly encrypted backup (.pskb, 30 copies kept) ──► folder you pick ──► laptop / mini PC archive
```

## 4. Phases

### Phase 2 (version 0.4.0): never lose anything
1. **Nothing is deleted.** Fading stays, but only to decide what to show first. Every count is kept for good. Words that drop out of the top 30,000 move to a *cold archive* inside the same encrypted file instead of being deleted. A real "Forget" still removes the word, because that's your choice.
2. **Learning journal**: an append-only log of what was learned each day (counts only, never whole messages), with a version number on its format. The working memory can be rebuilt from it at any time, and future algorithms can replay it from day one.
3. **Safe saving**: write to a temporary file, check it, then swap it in. Keep the last 3 good copies on the phone. If a file is damaged, fall back to the previous one automatically.
4. **Automatic nightly backup**: a `.pskb` every night while charging, to a folder you pick once. 30 daily and 12 monthly copies are kept. The backup password is entered once and stored locked in the Keystore, so backups run on their own. You still need the password to restore.
5. **Restore on a new phone or after a reset**: settings show "Restore from backup" and list the backups it finds.
6. **Laptop and mini PC archive**: the backup folder is copied to `D:\Projects\Plinthscapes-keyboard-data\` (and optionally the mini PC), so the history survives even if the phone is lost.

### Phase 3 (0.5.0): measure
1. An **outcome log** for every suggestion: was it shown, picked, ignored, or undone? Plus letters saved. Stored as counts per day, not text.
2. **My typing > Progress** screen: keystroke savings, top-3 accuracy, autocorrections undone, and swipe words fixed, shown per week with a trend line.

### Phase 4 (0.6.0): tune itself
1. **Nightly self-tuning** (only while charging and idle): replay the last few weeks of the journal, try new scoring weights, fade speeds and autocorrect confidence, and score each candidate on the most recent 7 days, which it didn't learn from.
2. **Champion against challenger**: new settings go live only if they beat the current ones. If live numbers then drop for 3 days, it rolls back automatically. Every change is listed in Progress.
3. Separate settings for each app kind (chat, email, Plinthscapes apps). Swipe decoding learns from the words you fix after a swipe.

### Phase 5 (0.7.0 onwards): small neural model
1. Add a small language model, either a transformer like FUTO's (tens of MB, GGUF, run with llama.cpp through the existing NDK build) or a CIFG-LSTM like Gboard's. It is mixed with the personal memory; it doesn't replace it.
2. **Fine-tune on the phone** from the journal, only while charging and idle. Check it against held-out data and keep the old model if the new one is worse, as in Phase 4.
3. Optional heavier training on the laptop GPU from the backups, with the improved model sent back in the next app update.

### Phase 6: reuse the data elsewhere
1. A laptop tool (`tools/pskb-export`) unlocks a backup with your password and writes plain, documented files: word frequencies, common phrases, your corrections, and snippets.
2. Uses: word suggestions in Plinthscapes OS and DOS Hub forms, a vocabulary list for voice typing, client-message templates, and spell lists for drawings and BOQs.

## 5. Decisions needed from the owner
1. **What gets kept?**
   - Recommended: *counts and short phrases only* (words, 2- and 3-word sequences, corrections). That covers everything above.
   - Alternative: *also keep full sentences* in the encrypted journal. That data is richer for later uses and for training a neural model, but it's a bigger privacy risk if the backup password ever leaks. Passwords, incognito typing and email addresses would still never be kept.
2. **Where do the automatic backups go?**
   - (a) A Google Drive folder, picked through the Android file picker. The files are already encrypted, so Google can't read them.
   - (b) A phone folder that Syncthing copies to the mini PC.
   - (c) A phone folder only, copied to the laptop over USB or adb when connected.
3. **Neural model**: either fine-tuned on the phone while charging (fully self-learning, uses some battery overnight), or trained on the laptop and shipped in updates.

## 6. Safety rules that stay
- No internet permission in the keyboard, ever. Backups leave the phone only through a folder you choose.
- Nothing is learned from password fields, incognito mode, or apps that ask for no learning.
- The signing key stays only in `D:\Projects\Plinthscapes-private-signing\keyboard\`. Updates always use it, so learned data is never wiped by a reinstall again.
