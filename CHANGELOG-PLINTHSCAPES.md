# Plinthscapes Keyboard changes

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
