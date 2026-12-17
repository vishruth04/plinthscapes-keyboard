**Must fix first**

- **KB-01–KB-04:** Make saving, replay and restore transactional before trusting them with the only copy of learned data.
- **KB-05–KB-07:** Fix deletion, never-learn enforcement and journal provenance.
- **KB-10–KB-11:** Stop automatic tuning from acting on incorrectly labelled or incorrectly replayed observations.
- **KB-12–KB-14:** Address backup memory growth, UI-thread backup work and Android’s automatic backup policy.

**I would not approve 0.7.0 as data-safe in its current form.** Normal typing has substantial useful coverage, but the persistence and recovery guarantees in the brief are stronger than the implementation provides.

I reviewed commit `f14213c4a01af0239c63b2ef1c978964d5fd0f5b`: all 15 Plinthscapes Kotlin files, the three named integration files, the changed HeliBoard hooks and their surrounding flows, and all seven Plinthscapes test files. The referenced code bundle is not present in this checkout, so the repository was the source of truth.

No files were created, modified or deleted. Final Git status remained the original untracked `REVIEW-BRIEF.md`. I did not run Gradle because it would create files. I independently reproduced the journal-framing, faded-probability and calculator-extraction problems in memory; I did **not** independently verify the claimed 230-test result.

For fixes that need a coordinated storage-format change, I distinguish the permanent repair from **complete temporary containment code**. Containment is not a claim that the affected feature has been fully repaired. Proposed code below has not been compiled or device-tested.

---

### KB-01 — Critical — The snapshot and replay mark cannot provide exactly-once recovery

**Files:** [PlinthscapesLearning.kt:87](/D:/Projects/plinthscapes-keyboard-review/app/src/main/java/com/plinthscapes/keyboard/learning/PlinthscapesLearning.kt:87), lines 137–157 and 164–170; [MemoryStore.kt:49](/D:/Projects/plinthscapes-keyboard-review/app/src/main/java/com/plinthscapes/keyboard/learning/MemoryStore.kt:49).

There are several independent failure windows:

1. `memory.v1.enc` is committed before `memory.mark.txt`. A crash between them leaves a new snapshot with an old mark. Restart replays events already included in the snapshot.
2. The mark is a wall-clock second. A word committed after the snapshot, but in the same second, fails `it.seconds > mark` and is not replayed.
3. `mark` is captured before `memory.writeTo()` takes its lock. Concurrent commits can enter the snapshot after that timestamp, then also qualify for replay.
4. `forceSave()` reads `memory.changeCount` **after** saving. A commit during encryption or file writing can therefore be marked saved although it was absent from the snapshot.
5. Clock changes and time-zone changes make timestamp/month filtering unsuitable as a durable replay cursor.
6. `memory.mark.txt` uses ordinary `writeText()`, so even its own replacement is not atomic.

`AtomicFile` protects the memory file’s replacement. It does not make the memory file, journal and mark one transaction.

**Permanent fix:** Give every learning mutation a durable, monotonically increasing ID. Store the last applied ID **inside the authenticated snapshot**, and replay strictly greater IDs in ID order. Capture the snapshot and its ID under the same mutation boundary. Make journal retries idempotent by ID. A separate recovery log is needed if the user-facing journal remains masked or paused.

Existing 0.5 files lack that boundary. Their precise already-applied journal suffix cannot always be inferred retrospectively; migration must preserve those originals and must not guess.

**Complete temporary containment:** If this version must be used before that migration is implemented, disable initialization of the Plinthscapes learning subsystem. This preserves existing files and leaves the upstream keyboard available. Replace `ensureLoaded()` with:

```kotlin
fun ensureLoaded(context: Context) {
    Log.e(
        TAG,
        "Plinthscapes learning is disabled until transactional checkpoint " +
            "and recovery migration is available. Existing files are preserved."
    )
}
```

This is deliberately a containment measure, not the permanent repair.

**Required tests:** Crash after each journal, snapshot and mark write; two commits within one second; commit during snapshot/encryption; backward clock adjustment; time-zone change across a month boundary; restart after `forceSave()` races with a commit.

---

### KB-02 — Critical — A torn journal chunk can hide every subsequent append

**File:** [JournalStore.kt:45](/D:/Projects/plinthscapes-keyboard-review/app/src/main/java/com/plinthscapes/keyboard/learning/JournalStore.kt:45), lines 107–128.

The reader stops at an incomplete chunk. The writer subsequently appends behind that incomplete chunk without repairing it.

Example:

```text
valid chunk | declared 100-byte chunk with only 20 bytes written | later valid chunks
```

The next read consumes later bytes as part of the damaged chunk, or stops before reaching them. “A crash can at worst cut the last chunk short” ceases to be true after the next append.

**Fix:** Before appending, establish a valid frame boundary, preserve any incomplete suffix for recovery, and remove that suffix from the active file. Also roll back completed writes if a multi-month append throws during the same invocation.

Complete replacement for `append()`:

```kotlin
@Synchronized
fun append(events: List<JournalEvent>) {
    if (events.isEmpty()) return
    check(dir.isDirectory || dir.mkdirs()) {
        "Could not create journal directory"
    }

    val originalLengths = LinkedHashMap<File, Long>()

    try {
        for ((month, list) in events.groupBy { monthOf(it.seconds) }) {
            val plain = ByteArrayOutputStream().also { bytes ->
                DataOutputStream(GZIPOutputStream(bytes)).use {
                    JournalCodec.write(list, it)
                }
            }.toByteArray()
            val sealed = seal(plain)
            val f = File(dir, month + EXT)

            java.io.RandomAccessFile(f, "rw").use { raf ->
                if (raf.length() == 0L) {
                    raf.write(MAGIC)
                    raf.writeByte(VERSION.toInt())
                    raf.fd.sync()
                }

                require(raf.length() >= 5L) {
                    "Incomplete journal header: $month"
                }
                raf.seek(0)
                val magic = ByteArray(4).also(raf::readFully)
                require(magic.contentEquals(MAGIC)) {
                    "Invalid journal header: $month"
                }
                require(raf.readUnsignedByte() == VERSION.toInt()) {
                    "Unsupported journal version: $month"
                }

                var validEnd = 5L
                val fileLength = raf.length()

                while (validEnd < fileLength) {
                    raf.seek(validEnd)
                    if (fileLength - validEnd < 4L) break

                    val length = raf.readInt()
                    if (length !in 28..(64 * 1024 * 1024)) break

                    val frameEnd = validEnd + 4L + length.toLong()
                    if (frameEnd > fileLength) break
                    validEnd = frameEnd
                }

                if (validEnd != fileLength) {
                    val recovery = File(
                        dir,
                        "$month$EXT.recovery-${java.util.UUID.randomUUID()}"
                    )
                    FileOutputStream(recovery).use { out ->
                        raf.seek(validEnd)
                        val buffer = ByteArray(8192)
                        var remaining = fileLength - validEnd
                        while (remaining > 0L) {
                            val count = raf.read(
                                buffer,
                                0,
                                minOf(buffer.size.toLong(), remaining).toInt()
                            )
                            check(count > 0)
                            out.write(buffer, 0, count)
                            remaining -= count
                        }
                        out.fd.sync()
                    }
                    raf.setLength(validEnd)
                    raf.fd.sync()
                }

                originalLengths[f] = validEnd
                raf.seek(validEnd)
                raf.writeInt(sealed.size)
                raf.write(sealed)
                raf.fd.sync()
            }
        }
    } catch (failure: Exception) {
        for ((f, length) in originalLengths.entries.toList().asReversed()) {
            try {
                java.io.RandomAccessFile(f, "rw").use {
                    it.setLength(length)
                    it.fd.sync()
                }
            } catch (rollbackFailure: Exception) {
                failure.addSuppressed(rollbackFailure)
            }
        }
        throw failure
    }
}
```

This repairs framing, not KB-01’s transaction protocol. For performance, a later implementation should cache a verified append position rather than scan frame headers on every append.

**Required tests:** Truncate at every byte of the header, length, IV, ciphertext and tag; restart, append, restart again; verify all intact later events remain readable.

---

### KB-03 — Critical — Startup can ignore recoverable data or declare partial recovery successful

**File:** [PlinthscapesLearning.kt:52](/D:/Projects/plinthscapes-keyboard-review/app/src/main/java/com/plinthscapes/keyboard/learning/PlinthscapesLearning.kt:52), especially lines 64–75.

- If the memory file is absent, `s.load()` returns `false`; the existing journal is never replayed.
- If loading fails, journal recovery can also fail, but execution still sets `loaded = true`.
- `JournalStore.read()` silently skips failed chunks, so even a nominally successful rebuild does not establish completeness.
- Losing the Keystore key is treated like ordinary corruption. In the legacy case, a new key can subsequently be created and a rebuilt/empty snapshot can replace the old snapshot.
- `loading` is volatile, but its check-and-set is not atomic. Two callers can queue initialization.

A keyboard should continue typing when learning storage fails. It should not consequently declare the learning store healthy and writable.

**Fix:** Fail closed for learning, preserve unreadable originals, and expose a recoverable error state in settings. Do not automatically publish an unverified rebuild.

Complete conservative replacement:

```kotlin
@Synchronized
fun ensureLoaded(context: Context) {
    if (loaded || loading || !isUserUnlocked(context)) return

    loading = true
    val app = context.applicationContext ?: context
    appContext = app

    io.execute {
        try {
            val s = MemoryStore(app)
            val j = JournalStore(app)

            val hasSnapshot = s.exists()
            val hasJournal = j.months().isNotEmpty()

            if (!hasSnapshot && hasJournal) {
                throw IllegalStateException(
                    "Journal exists without a snapshot; verified recovery is required"
                )
            }

            if (hasSnapshot) {
                check(s.load(memory)) { "Snapshot disappeared during loading" }

                if (hasJournal) {
                    throw IllegalStateException(
                        "Legacy timestamp-based replay requires migration " +
                            "to a transactional checkpoint"
                    )
                }
            }

            loadTuning(app)

            val statsFile = File(dir(app), STATS_FILE)
            stats.decode(
                if (statsFile.exists()) statsFile.readText() else null
            )

            store = s
            journalStore = j
            savedChangeCount = memory.changeCount
            loaded = true
            NightlyJob.schedule(app)
        } catch (e: Exception) {
            loaded = false
            store = null
            journalStore = null
            memory.clear()
            stats.decode(null)
            Log.e(
                TAG,
                "Learning storage needs recovery; original files were preserved",
                e
            )
        } finally {
            synchronized(this@PlinthscapesLearning) {
                loading = false
            }
        }
    }
}
```

This is containment for existing ambiguous files. The permanent migration from KB-01 must replace the intentional migration rejection.

**Required tests:** Missing snapshot with an intact journal; wrong/missing Keystore key; corrupt `datakey.v1`; one unreadable journal chunk; simultaneous IME and spell-checker initialization.

---

### KB-04 — Critical — Restore replaces live memory before the restore has succeeded

**Files:** [PlinthscapesBackup.kt:79](/D:/Projects/plinthscapes-keyboard-review/app/src/main/java/com/plinthscapes/keyboard/learning/PlinthscapesBackup.kt:79), [TextCorrectionScreen.kt:589](/D:/Projects/plinthscapes-keyboard-review/app/src/main/java/helium314/keyboard/settings/screens/TextCorrectionScreen.kt:589), [JournalStore.kt:83](/D:/Projects/plinthscapes-keyboard-review/app/src/main/java/com/plinthscapes/keyboard/learning/JournalStore.kt:83).

`readAll()` replaces live memory before journal extras are imported. A later malformed month, permission error, storage error or process death leaves a mixture of states.

Additional problems:

- Months absent from the backup remain from the current installation.
- Empty restored snippets do not replace existing snippets.
- Pending pre-restore events remain queued.
- Snapshot persistence is asynchronous, but the UI immediately says “Backup restored”.
- Monthly replacement falls back to deleting the destination before verifying that the second rename succeeded.
- `importPlain()` does not validate the version, chunk lengths or decoded journal contents before replacing the month.

**Permanent fix:** Stage and validate the complete backup into a new storage generation, including the snapshot, journal, snippets and checkpoint. Publish that generation with one atomic pointer change. Startup must select exactly one committed generation. Serialize this with saving and clearing.

**Complete temporary containment:** Disable the destructive restore action until that transaction exists:

```kotlin
@Composable
private fun RestorePreference(setting: Setting) {
    Preference(
        name = setting.title,
        description =
            "Restore is temporarily unavailable while transactional " +
            "restore is being repaired. Keep your existing backup files.",
        onClick = { }
    )
}
```

**Required tests:** Fail after every staged month and every publication step; restore an older backup over newer months; restore empty snippets; restore while events are pending; restore a valid encrypted backup containing malformed journal extras.

---

### KB-05 — Critical — “Forget everything” is not ordered with loading, learning or caches

**Files:** [PlinthscapesLearning.kt:176](/D:/Projects/plinthscapes-keyboard-review/app/src/main/java/com/plinthscapes/keyboard/learning/PlinthscapesLearning.kt:176), [GlideTyping.kt:88](/D:/Projects/plinthscapes-keyboard-review/app/src/main/java/helium314/keyboard/latin/GlideTyping.kt:88), [TanglishPack.kt:34](/D:/Projects/plinthscapes-keyboard-review/app/src/main/java/com/plinthscapes/keyboard/words/TanglishPack.kt:34).

Memory is cleared immediately, but files are deleted later.

Consequences include:

- An in-progress load can repopulate memory after the clear.
- A newly learned word can be included in `savedChangeCount` by the deletion task without having been saved.
- The personal glide decoder remains usable while its change-count difference is below 25.
- Tanglish spelling preferences remain in memory.
- Ranking history and autocorrect tuning remain.
- Deletion failures are largely ignored.

**Fix:** Make clear a serialized generation change, disable learning during it, invalidate all derived caches, and report failure instead of claiming completion. Existing external backups must be explicitly excluded from the wording unless separately deleted by the owner.

The KB-01 containment prevents this race while the generation-based implementation is built. These complete cache invalidation functions are also required:

```kotlin
// Add to GlideTyping.
fun invalidatePersonal() {
    personalDecoder = null
}
```

```kotlin
// Add to TanglishPack.
fun forgetPreferences() {
    preferred.clear()
}
```

```kotlin
// Add to MemorySuggestions.
@JvmStatic
fun resetJournalState() {
    lastShown = null
    pickedWord = null
    pickedMillis = 0L
    lastSwipe = null
}
```

A proper clear transaction must invoke all three before enabling the new generation. Merely adding these calls to the existing `clearAll()` is insufficient.

**Required tests:** Clear during loading, saving and nightly work; type immediately after clearing; swipe a previously known word after clearing; force each deletion to fail; restart after every clear phase.

---

### KB-06 — Critical — Never-learn apps still reach HeliBoard’s own learning

**Files:** [InputLogic.java:1726](/D:/Projects/plinthscapes-keyboard-review/app/src/main/java/helium314/keyboard/latin/inputlogic/InputLogic.java:1726), [DictionaryFacilitatorImpl.kt:320](/D:/Projects/plinthscapes-keyboard-review/app/src/main/java/helium314/keyboard/latin/DictionaryFacilitatorImpl.kt:320).

The app exclusion is checked inside `MemorySuggestions.canLearn()`. Returning from that hook does not return from `DictionaryFacilitatorImpl.addToUserHistory()`.

HeliBoard can therefore continue writing its user history, and potentially its opted-in personal dictionary, for banking/payment apps and owner-excluded apps.

The settings promise says nothing typed in these apps is learned or recorded. That promise currently does not hold across the keyboard.

**Fix:** Apply the app policy before entering either learning implementation.

Complete replacement:

```java
private void performAdditionToUserHistoryDictionary(
        final SettingsValues settingsValues,
        final String suggestion,
        @NonNull final NgramContext ngramContext) {
    if (com.plinthscapes.keyboard.learning.PlinthscapesLearning.INSTANCE
            .isNeverLearnApp(
                    settingsValues.mInputAttributes
                            .mTargetApplicationPackageName)) {
        return;
    }

    if ((!settingsValues.needsToLookupSuggestions()
            && !mWordComposer.isBatchMode())
            || TextUtils.isEmpty(suggestion)) {
        return;
    }

    final boolean wasAutoCapitalized =
            mWordComposer.wasAutoCapitalized()
                    && !mWordComposer.isMostlyCaps();
    final String word =
            StringUtilsKt.stripTrailingSeparatorsAndConnectors(
                    suggestion,
                    settingsValues.mSpacingAndPunctuations);

    if (settingsValues.mIncognitoModeEnabled
            || mConnection.hasSlowInputConnection()) {
        mDictionaryFacilitator.adjustConfidences(
                word, wasAutoCapitalized);
        return;
    }

    final long timestamp =
            TimeUnit.MILLISECONDS.toSeconds(
                    System.currentTimeMillis());
    mDictionaryFacilitator.addToUserHistory(
            word,
            wasAutoCapitalized,
            ngramContext,
            timestamp,
            settingsValues.mBlockPotentiallyOffensive);
}
```

The direct emoji-history path also needs the same app-policy guard.

**Required tests:** Exercise typed words, picks, swipes and emoji history in an excluded app; assert no changes to Plinthscapes memory, journal, stats, HeliBoard history or the system personal dictionary.

---

### KB-07 — Critical — Private-field suggestion state can be reused in a public-field journal event

**File:** [MemorySuggestions.kt:89](/D:/Projects/plinthscapes-keyboard-review/app/src/main/java/helium314/keyboard/latin/MemorySuggestions.kt:89), lines 224–252.

`apply()` captures `lastShown` whenever memory is active. `isActive()` does not check incognito, password/no-learning policy or the never-learn list.

`lastShown`, `lastSwipe` and pick state are global and are not reset by `InputLogic.startInput()`. A later permitted commit can consume state produced for another field. The old typed text can consequently enter the journal.

**Fix:** Scope provenance to an editor session and an actual commit. As immediate containment, do not activate personal processing in excluded fields and clear state at every session boundary.

Complete replacement:

```kotlin
fun isActive(): Boolean {
    if (!PlinthscapesLearning.isReady) return false
    val settings = Settings.getValues() ?: return false
    val attributes = settings.mInputAttributes

    return settings.mPlinthscapesMemoryEnabled &&
        !settings.mIncognitoModeEnabled &&
        attributes.mIsGeneralTextInput &&
        !PlinthscapesLearning.isNeverLearnApp(
            attributes.mTargetApplicationPackageName
        )
}
```

Use the complete `resetJournalState()` from KB-05 at input start, input finish and subtype change. The permanent fix is immutable commit provenance, described next.

**Required tests:** Incognito → public field, excluded app → permitted app, password → normal field, and cancelled swipe → normal typing, all within the current 10/20-second windows.

---

### KB-08 — High — Entry method and chosen index are inferred from the wrong state

**Files:** [MemorySuggestions.kt:224](/D:/Projects/plinthscapes-keyboard-review/app/src/main/java/helium314/keyboard/latin/MemorySuggestions.kt:224), [Suggest.kt:100](/D:/Projects/plinthscapes-keyboard-review/app/src/main/java/helium314/keyboard/latin/Suggest.kt:100), [InputLogic.java:2475](/D:/Projects/plinthscapes-keyboard-review/app/src/main/java/helium314/keyboard/latin/inputlogic/InputLogic.java:2475).

The current inference is not reliable:

- Autocorrect’s internal empty-word query can overwrite `lastShown`.
- Spell-checker queries also call the same suggestion hook.
- Cached next-word suggestions need not refresh `lastShown`.
- A recent unused swipe wins over a subsequent manual pick.
- Google-library swipes never populate the built-in `lastSwipe`.
- Multi-word picks intentionally fail the `single` checks, so phrase words are journaled as typed and do not receive equivalent pick learning.
- The recorded candidate order is before personal reranking and before final display transformations. Its index is not necessarily the chosen displayed rank.

**Fix:** Capture method, typed text, editor/session ID, offered candidates and selected candidate at `commitChosenWord()`. Pass that evidence through the learning call; do not reconstruct it using elapsed time. Record phrase selection as one selection with its constituent word mutations, rather than pretending each word was independently typed.

Until then, automatic tuning must be disabled—see the complete containment functions in KB-11. Do not “fix” this by widening the time windows.

**Required tests:** Every commit type, cached predictions, autocorrect’s nested query, alternate swipe pick, Google-library swipe, phrase pick, app-defined completion, resumed-word correction and rejected/cancelled swipe.

---

### KB-09 — High — A successful journal append can be appended again after an unrelated failure

**File:** [PlinthscapesLearning.kt:139](/D:/Projects/plinthscapes-keyboard-review/app/src/main/java/com/plinthscapes/keyboard/learning/PlinthscapesLearning.kt:139).

Journal append and plaintext stats saving share one `try`.

If append succeeds but `stats.encode()` or `writeText()` fails, the entire event batch is put back into `pendingEvents`. The next save appends it again.

A partial multi-month append has a similar retry problem.

**Fix:** Separate durable journal acknowledgement from auxiliary stats saving, and make batches idempotent under KB-01’s protocol. This complete helper separates the two failure domains:

```kotlin
private fun saveJournalBatch(events: List<JournalEvent>): Boolean {
    if (events.isEmpty()) return true
    val journal = journalStore ?: return false

    try {
        journal.append(events)
    } catch (e: Exception) {
        Log.w(TAG, "could not save journal", e)
        return false
    }

    try {
        appContext?.let {
            File(dir(it), STATS_FILE).writeText(stats.encode())
        }
    } catch (e: Exception) {
        Log.w(TAG, "journal saved, but stats could not be saved", e)
    }

    return true
}
```

Only a `false` return may requeue the batch. This helper still depends on append being atomic/idempotent; KB-02 addresses ordinary in-process partial-write rollback, while KB-01 addresses crash-safe identity.

**Required test:** Make stats writing fail immediately after a successful append and assert each journal event exists exactly once.

---

### KB-10 — Medium — The faded Kneser–Ney formula is not normalized

**File:** [PersonalMemory.kt:398](/D:/Projects/plinthscapes-keyboard-review/app/src/main/java/com/plinthscapes/keyboard/learning/PersonalMemory.kt:398).

Capping the back-off coefficient at 1 does not make the distribution sound.

For faded counts `1.0` and `0.1`, total `1.1`, discount `0.75`, and lower-order probabilities `0.5/0.5`, the current formula gives:

```text
0.7272727 + 0.5 = 1.2272727
```

Clamping each word’s result to `[0,1]` does not repair the total distribution.

Also, sequence pruning removes counts without subtracting them from `followTotals`, so numerator and denominator can describe different active populations.

**Fix:** Redistribute the discount mass actually removed, `sum(min(D, count))`, over the active context. Maintain followers for every context, rather than only bigrams.

Complete replacements:

```kotlin
private fun typeAdded(seqKey: String) {
    val ctx = contextOf(seqKey)
    val word = seqKey.substringAfterLast(SEP)

    followTypes[ctx] = (followTypes[ctx] ?: 0) + 1
    followers.getOrPut(ctx) { HashSet() }.add(word)

    if (ctx.indexOf(SEP) < 0) {
        precedeTypes[word] = (precedeTypes[word] ?: 0) + 1
        bigramTypes++
    }
}
```

```kotlin
private fun typeRemoved(seqKey: String) {
    val ctx = contextOf(seqKey)
    val word = seqKey.substringAfterLast(SEP)

    val count = (followTypes[ctx] ?: 0) - 1
    if (count <= 0) followTypes.remove(ctx)
    else followTypes[ctx] = count

    followers[ctx]?.let {
        it.remove(word)
        if (it.isEmpty()) followers.remove(ctx)
    }

    if (ctx.indexOf(SEP) < 0) {
        val preceding = (precedeTypes[word] ?: 0) - 1
        if (preceding <= 0) precedeTypes.remove(word)
        else precedeTypes[word] = preceding
        bigramTypes = max(0, bigramTypes - 1)
    }
}
```

```kotlin
private fun contextProbability(
    key: String,
    prev1: String?,
    prev2: String?,
    nowSeconds: Long,
    prev3: String?
): Double {
    val p1 = prev1?.let(::cleanWord)?.let(::keyOf) ?: return 0.0
    val p2 = prev2?.let(::cleanWord)?.let(::keyOf)
    val p3 = if (p2 == null) null
        else prev3?.let(::cleanWord)?.let(::keyOf)

    val contexts = buildList {
        add(p1)
        if (p2 != null) add(p2 + SEP + p1)
        if (p3 != null) add(p3 + SEP + p2 + SEP + p1)
    }

    var probability = if (bigramTypes > 0) {
        (precedeTypes[key] ?: 0).toDouble() / bigramTypes
    } else {
        0.0
    }

    for (ctx in contexts) {
        var total = 0.0
        var removedMass = 0.0
        var targetCount = 0.0

        for (word in followers[ctx].orEmpty()) {
            val count = sequences[ctx + SEP + word]
                ?.at(nowSeconds, halfLifeSeconds) ?: continue
            if (count <= 0.0) continue

            total += count
            removedMass += min(DISCOUNT, count)
            if (word == key) targetCount = count
        }

        if (total > 0.0) {
            probability =
                max(targetCount - DISCOUNT, 0.0) / total +
                (removedMass / total) * probability
        }
    }

    return probability.coerceIn(0.0, 1.0)
}
```

This is normalized interpolated absolute discounting with a continuation unigram. Calling the higher-order implementation full Kneser–Ney would additionally require the appropriate lower-order continuation counts.

The calculation above scans a context’s followers. Cache its aggregate discounted mass with explicit invalidation before using this implementation on the typing path.

**Required tests:** Sum probabilities over the vocabulary for fresh, mixed-age, pruned and deleted contexts; verify totals stay approximately 1.

---

### KB-11 — High — Automatic tuning is optimizing unreliable and mismatched observations

**Files:** [SelfTuner.kt:48](/D:/Projects/plinthscapes-keyboard-review/app/src/main/java/com/plinthscapes/keyboard/learning/SelfTuner.kt:48), lines 111–140; [ReplayBench.kt:28](/D:/Projects/plinthscapes-keyboard-review/app/src/main/java/com/plinthscapes/keyboard/learning/ReplayBench.kt:28).

Beyond KB-08:

- Production divides negative scores by the multiplier; evaluation multiplies them. Those transformations can rank candidates in opposite directions.
- Events whose desired word is absent are excluded, inflating apparent success.
- An autocorrected word is treated as the intended answer even when a later `UNDO` rejects it.
- The 90-day replay starts with a cold memory, unlike production’s older accumulated memory.
- `chosenIndex` and pre-reranking observations do not establish what the user actually saw.
- The same overlapping hold-out is reused nightly.
- At 200 hold-out events, `MIN_GAIN = 0.005` can amount to one changed top-1 outcome. That is not a statistical confidence criterion.
- Rollback has no adoption timestamp and is not restricted to post-adoption observations.
- Glide changes have no corresponding persisted rollback history.
- Manual “Undo last tuning” restores ranking only, leaving glide and autocorrect changes.

The objective `top1 + 0.5 × top3` is a defensible utility choice: top-1 receives total weight 1.5 because it also counts in top-3. The problem is the evidence and adoption rule.

**Fix:** Correct provenance and production-equivalent replay first. Use paired per-event gains with day/session-level uncertainty, record adoption time, and validate on genuinely later observations.

Complete temporary containment functions:

```kotlin
fun tuneRanking(
    events: List<JournalEvent>,
    current: RankingParams,
    nowSeconds: Long,
    random: Random
): TuneResult<RankingParams> {
    val scores = evaluateRanking(
        events,
        listOf(current),
        nowSeconds - HOLD_SECONDS
    ).single()
    return TuneResult(
        false, current,
        scores.first, scores.second,
        scores.first, scores.second,
        "ranking: automatic changes paused until replay provenance is repaired"
    )
}
```

```kotlin
fun tuneGlide(
    events: List<JournalEvent>,
    current: GlideWeights,
    nowSeconds: Long,
    random: Random
): TuneResult<GlideWeights> {
    val scores = evaluateGlide(
        events,
        listOf(current),
        nowSeconds - HOLD_SECONDS
    ).single()
    return TuneResult(
        false, current,
        scores.first, scores.second,
        scores.first, scores.second,
        "swipe: automatic changes paused until commit provenance is repaired"
    )
}
```

Retain the original default arguments when replacing these declarations.

```kotlin
fun tuneAutocorrect(
    events: List<JournalEvent>,
    current: Float,
    nowSeconds: Long
): Pair<Float, String> =
    current.coerceIn(-0.05f, 0.15f) to
        "autocorrect: automatic changes paused until corrections " +
        "and their undo events can be matched reliably"
```

The current undo-rate rule also repeatedly acts on substantially the same two-week evidence, allowing several nightly steps from one old episode. Pair each undo to a correction and require fresh evidence between adjustments.

**Required tests:** Negative scores; desired word absent; commit followed by undo; repeated nightly evaluation with no new events; adoption followed by genuinely new adverse events; glide/autocorrect rollback.

---

### KB-12 — High — Forever journals are loaded into memory wholesale for every full backup

**Files:** [NightlyBackup.kt:51](/D:/Projects/plinthscapes-keyboard-review/app/src/main/java/com/plinthscapes/keyboard/learning/NightlyBackup.kt:51), [PlinthscapesBackup.kt:40](/D:/Projects/plinthscapes-keyboard-review/app/src/main/java/com/plinthscapes/keyboard/learning/PlinthscapesBackup.kt:40), lines 63–77.

`extras()` materializes every decrypted journal month. `write()` then builds more complete byte arrays before encryption. Restore also reads and decrypts the entire backup and allocates its expanded contents.

This eventually risks an out-of-memory process death. Catching `Throwable` is not a reliable recovery strategy for that condition.

For scale, **if** journal storage averages 200 bytes/event and the owner produces 5,000 events/day, that is about 365 MB/year before backup-container overhead. This is an illustrative calculation, not a measured compression result. Keeping approximately 40 full-history copies multiplies the storage requirement.

**Fix:** Stream monthly data, and use a versioned chunk-authenticated backup format for bounded-memory restore. As an immediate improvement, `extras()` can be lazy and v2 backup writing can stream.

Complete lazy `extras()`:

```kotlin
fun extras(c: Context): Map<String, ByteArray> {
    val journal = PlinthscapesLearning.journal() ?: JournalStore(c)
    val months = journal.months()

    return object : AbstractMap<String, ByteArray>() {
        override val entries:
            Set<Map.Entry<String, ByteArray>>
            get() = object :
                AbstractSet<Map.Entry<String, ByteArray>>() {
                override val size: Int get() = months.size

                override fun iterator():
                    Iterator<Map.Entry<String, ByteArray>> {
                    val iterator = months.iterator()
                    return object :
                        Iterator<Map.Entry<String, ByteArray>> {
                        override fun hasNext() = iterator.hasNext()

                        override fun next():
                            Map.Entry<String, ByteArray> {
                            val month = iterator.next()
                            return java.util.AbstractMap.SimpleImmutableEntry(
                                "journal/$month",
                                journal.exportPlain(month)
                            )
                        }
                    }
                }
            }
    }
}
```

Complete streaming replacement for v2 `write()`:

```kotlin
fun write(
    memory: PersonalMemory,
    snippets: String,
    password: CharArray,
    out: OutputStream,
    extras: Map<String, ByteArray>
) {
    require(password.size >= MIN_PASSWORD) { "password too short" }

    val memoryBytes = ByteArrayOutputStream().also { bytes ->
        DataOutputStream(bytes).use(memory::writeTo)
    }.toByteArray()

    val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
    val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(
        Cipher.ENCRYPT_MODE,
        key(password, salt),
        GCMParameterSpec(128, iv)
    )
    cipher.updateAAD(MAGIC + VERSION)

    out.write(MAGIC)
    out.write(byteArrayOf(VERSION))
    out.write(salt)
    out.write(iv)

    val nonClosingOutput = object : java.io.FilterOutputStream(out) {
        override fun close() {
            flush()
        }
    }

    DataOutputStream(
        GZIPOutputStream(
            javax.crypto.CipherOutputStream(nonClosingOutput, cipher)
        )
    ).use { data ->
        data.writeInt(memoryBytes.size)
        data.write(memoryBytes)

        val snippetBytes = snippets.toByteArray(Charsets.UTF_8)
        data.writeInt(snippetBytes.size)
        data.write(snippetBytes)

        data.writeInt(extras.size)
        for ((name, bytes) in extras) {
            data.writeUTF(name)
            data.writeInt(bytes.size)
            data.write(bytes)
        }
    }

    out.flush()
}
```

Retain the original `extras = emptyMap()` default argument.

This bounds backup construction to roughly the memory snapshot plus one exported month and crypto buffers. It does **not** fix unbounded v2 restore. Chunked v3 restore must authenticate and validate staged contents before publication.

**Required tests:** Multi-year synthetic history under a constrained heap; oversized and negative lengths; decompression bombs; interrupted backup; restore of all supported versions.

---

### KB-13 — High — Manual backup/restore runs expensive work on the main thread

**File:** [TextCorrectionScreen.kt:555](/D:/Projects/plinthscapes-keyboard-review/app/src/main/java/helium314/keyboard/settings/screens/TextCorrectionScreen.kt:555), lines 586–601.

Activity-result callbacks and password callbacks run UI work. They currently perform PBKDF2, complete journal exports/imports, encryption, compression and document-provider I/O inline.

A slow SAF provider or large journal can freeze settings and cause an ANR. Manual backup also bypasses the learning executor, so it can overlap a journal drain and capture memory/journal at different boundaries.

**Fix:** Serialize snapshot capture with the learning store; perform encryption and provider I/O on a worker; post only status changes to the main thread. The transactional capture from KB-01 is needed for consistency.

A complete reusable worker function is:

```kotlin
private fun runBackupWork(
    work: () -> Unit,
    finished: (Throwable?) -> Unit
) {
    val main = android.os.Handler(android.os.Looper.getMainLooper())

    Thread({
        val failure = try {
            work()
            null
        } catch (e: Exception) {
            e
        }

        main.post {
            finished(failure)
        }
    }, "ps-backup-ui").apply {
        priority = Thread.MIN_PRIORITY
        start()
    }
}
```

Use this only around an already captured, immutable export. Moving the current live-memory export directly into this helper would fix UI blocking but leave snapshot consistency unresolved.

Also clear the password on document-picker cancellation; the current `uri == null` return skips the `finally` that clears it.

**Required tests:** Slow provider, provider cancellation, rotation during picker/password entry, backup while typing, and UI responsiveness during PBKDF2.

---

### KB-14 — Critical — Android automatic backup contradicts “only password-locked backup leaves the phone”

**File:** [AndroidManifest.xml:22](/D:/Projects/plinthscapes-keyboard-review/app/src/main/AndroidManifest.xml:22).

The application has `android:allowBackup="true"` and no explicit extraction rules.

Android’s backup system can include internal files and shared preferences independently of this app’s INTERNET permission. Snippets are plaintext preferences. Encrypted memory/key-wrapper files may also be transferred without their usable Keystore key. Therefore both the privacy claim and the recovery expectation need correction. [Android Auto Backup documentation](https://developer.android.com/identity/data/autobackup).

**Fix:** Explicitly exclude automatic cloud and device-transfer backup for this app’s private data; retain password-protected `.pskb` as the supported transfer mechanism.

Set application attributes to:

- `android:allowBackup="false"`
- `android:fullBackupContent="@xml/backup_exclusions"`
- `android:dataExtractionRules="@xml/data_extraction_rules"`

Complete proposed `res/xml/backup_exclusions.xml`:

```xml
<?xml version="1.0" encoding="utf-8"?>
<full-backup-content>
    <exclude domain="root" path="." />
    <exclude domain="file" path="." />
    <exclude domain="database" path="." />
    <exclude domain="sharedpref" path="." />
    <exclude domain="external" path="." />
    <exclude domain="device_root" path="." />
    <exclude domain="device_file" path="." />
    <exclude domain="device_database" path="." />
    <exclude domain="device_sharedpref" path="." />
</full-backup-content>
```

Complete proposed `res/xml/data_extraction_rules.xml`:

```xml
<?xml version="1.0" encoding="utf-8"?>
<data-extraction-rules>
    <cloud-backup>
        <exclude domain="root" path="." />
        <exclude domain="file" path="." />
        <exclude domain="database" path="." />
        <exclude domain="sharedpref" path="." />
        <exclude domain="external" path="." />
        <exclude domain="device_root" path="." />
        <exclude domain="device_file" path="." />
        <exclude domain="device_database" path="." />
        <exclude domain="device_sharedpref" path="." />
    </cloud-backup>
    <device-transfer>
        <exclude domain="root" path="." />
        <exclude domain="file" path="." />
        <exclude domain="database" path="." />
        <exclude domain="sharedpref" path="." />
        <exclude domain="external" path="." />
        <exclude domain="device_root" path="." />
        <exclude domain="device_file" path="." />
        <exclude domain="device_database" path="." />
        <exclude domain="device_sharedpref" path="." />
    </device-transfer>
</data-extraction-rules>
```

Verify the merged release manifest and actual backup/transfer behavior. `allowBackup=false` alone is not a sufficient device-transfer assumption across manufacturers. [Android backup control rules](https://developer.android.com/identity/data/autobackup#EnablingAutoBackup).

---

### KB-15 — Medium — Calculator extraction silently drops a leading minus or decimal point

**File:** [SmartChips.kt:150](/D:/Projects/plinthscapes-keyboard-review/app/src/main/java/com/plinthscapes/keyboard/chips/SmartChips.kt:150).

The expression regex requires its first numeric character to be a digit.

Consequently:

```text
-5*2=   → extracts 5*2   → offers 10
.5*2=   → extracts 5*2   → offers 10
```

The recursive-descent parser itself can parse a leading minus and `.5`; extraction removes the information first.

**Fix:** Extract the full numeric expression including unary signs and leading decimal points. Complete replacement for `numberChips()`:

```kotlin
private fun numberChips(raw: String): List<Chip>? {
    val expressionPattern = Regex(
        """(?<![\p{L}\p{N}_.])[-+₹(.\d][\d.,+\-*/xX×÷%()₹ ]*$"""
    )
    val match = expressionPattern.find(raw) ?: return null
    val expression = match.value.trim()
    val expressionStart =
        match.range.first + match.value.length -
            match.value.trimStart().length

    val before = raw.substring(0, expressionStart)
        .trimEnd()
        .lowercase(Locale.ROOT)
    val money = expression.contains('₹') ||
        before.endsWith("rs") ||
        before.endsWith("rs.") ||
        before.endsWith("inr")

    val value = Calc(expression.replace("₹", "")).parse()
        ?: return null
    if (!value.isFinite() || abs(value) >= 1e15) return null

    val hasOperator = Regex(
        """\d\s*[)%]?\s*[+\-*/xX×÷]\s*[-+(₹.]*\s*\d"""
    ).containsMatchIn(expression) || expression.contains('%')

    val decimals =
        if (abs(value - Math.round(value)) < 1e-9) 0 else 2
    val words = inWords(value)

    if (hasOperator) {
        val chips = arrayListOf(
            Chip(indian(value, decimals), 0),
            Chip(plain(value, decimals), 0)
        )
        if (words != null) {
            chips += Chip(
                if (money) "Rupees $words Only" else words,
                0
            )
        }
        return chips.distinctBy { it.text }
    }

    if (abs(value) < 1000 && decimals == 0 && !money) return null

    val deleteBefore = raw.length - expressionStart + 1
    val rupeeSign = expression.contains('₹')
    val chips = arrayListOf(
        Chip(
            (if (rupeeSign) "₹" else "") + indian(value, decimals),
            deleteBefore
        )
    )
    if (words != null) {
        chips += Chip(
            if (money && !rupeeSign) "$words Only"
            else "Rupees $words Only",
            deleteBefore
        )
    }
    chips += Chip(short(value), deleteBefore)
    return chips.distinctBy { it.text }
}
```

Separately, use `BigDecimal.valueOf(value)` rather than `BigDecimal(value)` in formatting functions to avoid exposing binary floating-point representation during decimal rounding.

**Required tests:** `-5*2=`, `.5*2=`, `-.5*2=`, negative amounts, unary signs inside parentheses, uppercase `X`, rounding boundaries, and compound percentage expressions with explicitly documented semantics.

---

### KB-16 — High — Chip deletion is not tied to the text that produced the chip

**Files:** [SmartChipSuggestions.kt:29](/D:/Projects/plinthscapes-keyboard-review/app/src/main/java/helium314/keyboard/latin/SmartChipSuggestions.kt:29), [InputLogic.java:298](/D:/Projects/plinthscapes-keyboard-review/app/src/main/java/helium314/keyboard/latin/inputlogic/InputLogic.java:298).

`lastChips` is a global text→chip map. A pick is accepted by source type and output text alone. The code then deletes `deleteBefore` characters without confirming that the current cursor still follows the expression/snippet that produced the chip.

A delayed suggestion, cursor move or editor switch can therefore delete unrelated text. The chip branch also sits outside the later suggestion-fetch exception handler.

**Fix:** Bind the offer to the editor session, sequence number and exact source suffix. Revalidate immediately before deleting. Store the chip with the suggestion rather than resolving it through a global output-text map.

Complete conservative replacement for `chipFor()` until that binding is implemented:

```kotlin
@JvmStatic
fun chipFor(info: SuggestedWordInfo): Chip? {
    if (info.mSourceDict?.mDictType != TYPE_SMART_CHIP) return null
    val chip = lastChips[info.mWord] ?: return null

    // Inserting an answer is safe without deleting surrounding text.
    // Replacement chips require editor/session/source validation first.
    return chip.takeIf { it.deleteBefore == 0 }
}
```

This contains unintended deletion but temporarily disables replacement-style date, amount and snippet chips. It must be paired with hiding those replacement offers, rather than allowing them to fall through as ordinary word picks.

**Required tests:** Generate a chip, move the cursor, then tap; switch editors before an async result returns; identical output text from two expressions; a disconnected or slow InputConnection.

---

### KB-17 — High — Blocked/forgotten words can remain in the built-in glide decoder

**File:** [GlideTyping.kt:88](/D:/Projects/plinthscapes-keyboard-review/app/src/main/java/helium314/keyboard/latin/GlideTyping.kt:88), lines 101–125.

The personal decoder is reused while the change-count difference is below 25. Blocking or clearing usually changes the count by only one.

For a blocked word, the prior returns `-1000`, but that is only a penalty. The decoder can still return it when alternatives are weak or absent; the final conversion clamps its score to at least 1. The facilitator filters HeliBoard’s blacklist, not `PersonalMemory.isBlocked()`.

**Fix:** Invalidate immediately on clear/block and enforce a final hard exclusion. Do not encode “never suggest” as a finite ranking penalty.

A complete filtering helper is:

```kotlin
private fun permittedResults(
    results: List<com.plinthscapes.keyboard.glide.GlideResult>
): List<com.plinthscapes.keyboard.glide.GlideResult> {
    val memory = PlinthscapesLearning.memory
    return results.filterNot { memory.isBlocked(it.word) }
}
```

Apply this to the merged main/personal result list **before** journaling and selecting the best score, and call `invalidatePersonal()` from KB-05 immediately when a word is blocked.

For cache construction, read the word snapshot and its change count together under `synchronized(memory)`; otherwise a decoder built from an old word list can be labelled with a newer change count.

**Required tests:** Block the only matching glide word; clear then swipe immediately; block a word present in both the main dictionary and personal decoder; mutate memory during decoder construction.

---

### KB-18 — Medium — Tanglish’s setting does not control its inclusion in glide typing

**File:** [GlideTyping.kt:52](/D:/Projects/plinthscapes-keyboard-review/app/src/main/java/helium314/keyboard/latin/GlideTyping.kt:52).

`TanglishPack.chatWords()` is always added to the cached main glide word list. `mPlinthscapesTanglish` is checked only in ordinary extras.

Turning Tanglish off therefore does not remove those words from built-in glide typing. Cached word lists also survive dictionary replacement for the same locale.

**Fix:** Include the Tanglish setting and dictionary generation in the cache identity, or keep optional packs in separately enabled decoders. Invalidate the relevant caches when either changes.

Complete invalidation function:

```kotlin
fun invalidateDictionaries() {
    wordLists.clear()
    mainDecoder = null
    personalDecoder = null
}
```

A loader-generation token is also required so an already-running loader cannot republish an obsolete list after invalidation. Clearing the map alone does not solve that race.

**Required tests:** Toggle Tanglish both ways before and after the first swipe; replace a dictionary while loading; switch locale during a load.

---

### KB-19 — Medium — Nightly work ignores job cancellation and can delay journal durability

**Files:** [NightlyJob.kt:22](/D:/Projects/plinthscapes-keyboard-review/app/src/main/java/com/plinthscapes/keyboard/learning/NightlyJob.kt:22), [PlinthscapesLearning.kt:245](/D:/Projects/plinthscapes-keyboard-review/app/src/main/java/com/plinthscapes/keyboard/learning/PlinthscapesLearning.kt:245).

`onStopJob()` requests retry but does not stop anything. Android explicitly requires the work to stop; the job wakelock is released after this callback. [JobService lifecycle documentation](https://developer.android.com/reference/android/app/job/JobService#onStopJob(android.app.job.JobParameters)).

Tuning and full-history backup also run on the same single executor that saves the journal. While they run, “saved every 20 seconds” is no longer a meaningful upper bound. Pending events can grow for the entire nightly operation.

`PREF_LAST_NIGHTLY` is advanced before successful completion, so a failure can suppress another normal attempt for 20 hours.

**Fix:** Keep the durability executor short-lived. Run tuning on an immutable bounded snapshot using a separately cancellable worker; check cancellation in evaluation loops and between backup chunks. Persist successful completion separately from attempted execution.

Complete cancellation check for use at those boundaries:

```kotlin
private fun checkCancelled() {
    if (Thread.currentThread().isInterrupted) {
        throw java.util.concurrent.CancellationException(
            "Nightly work was cancelled"
        )
    }
}
```

This helper must be wired to the actual worker future cancelled by `onStopJob()`; adding it without owning/cancelling that future would accomplish nothing.

Samsung background behavior cannot be established from this repository. Test the real Fold with screen-off, unplugging, leaving idle, process death and restricted battery settings. The UI should describe backups as opportunistic and display the last **successful** copy.

---

### KB-20 — Medium — The advertised word/history retention model is incomplete

**Files:** [PersonalMemory.kt:159](/D:/Projects/plinthscapes-keyboard-review/app/src/main/java/com/plinthscapes/keyboard/learning/PersonalMemory.kt:159), lines 237–248, 337–345 and 474; [TypingJournal.kt:114](/D:/Projects/plinthscapes-keyboard-review/app/src/main/java/com/plinthscapes/keyboard/learning/TypingJournal.kt:114).

Several distinct details matter:

- Archived words retain display, lifetime total and timestamp, but lose faded uses, picks, rejects, group counts and capitalization evidence. “Brought back with its history” overstates what is restored.
- Deletion reduces total uses but does not undo the corresponding `perGroup` or capitalization counts.
- Block/unblock actions are not journal events, so rebuilding from the journal loses those decisions.
- Masked words cannot reconstruct the original memory exactly.
- Pausing the journal still permits new memory learning, so the journal is not a complete recovery source.
- `nextWords()` does not enforce `minUsesToSuggest`, despite that setting’s stated protection against one-off typos.

**Fix:** Persist complete archived entries or narrow the documented promise; log all learning mutations in a separate encrypted recovery stream; preserve user block decisions independently of statistical reconstruction.

Complete replacement for the local next-word eligibility issue:

```kotlin
@Synchronized
fun nextWords(
    prev1: String?,
    prev2: String?,
    group: AppGroup,
    nowSeconds: Long,
    limit: Int,
    prev3: String?
): List<Ranked> {
    val p1 = prev1?.let(::cleanWord)?.let(::keyOf)
        ?: return emptyList()

    val ranked = ArrayList<Ranked>()
    for (word in followers[p1].orEmpty()) {
        val sequence = sequences[p1 + SEP + word] ?: continue
        val entry = words[word] ?: continue

        if (entry.blocked || entry.total < minUsesToSuggest) continue
        if (sequence.at(nowSeconds, halfLifeSeconds) < 0.9) continue

        ranked += Ranked(
            entry.display,
            score(word, entry, prev1, prev2, group, nowSeconds, prev3)
        )
    }

    return ranked.sortedByDescending { it.strength }
        .take(limit.coerceAtLeast(0))
}
```

Retain the original `prev3 = null` default argument.

**Required tests:** Archive→restore equivalence for all entry fields; delete→group-share equivalence; block→restart→rebuild; learning while journal-paused; a one-off typo as a next-word candidate.

---

**End-to-end flow assessment**

The normal integration is:

```text
key / prediction request
  → DictionaryFacilitatorImpl.getSuggestionResults()
  → upstream dictionary results
  → MemorySuggestions.apply()
  → Suggest’s capitalization, deduplication and autocorrect checks
  → InputLogic.commitChosenWord()
  → performAdditionToUserHistoryDictionary()
  → DictionaryFacilitatorImpl.addToUserHistory()
  → MemorySuggestions.onWordsCommitted()
  → PersonalMemory + pending journal events
  → background journal append / occasional snapshot
  → nightly replay evaluation and backup
```

The built-in swipe branch returns early from `getSuggestionResults()` and bypasses `MemorySuggestions.apply()`. It instead applies the personal prior inside the glide decoder. Google-library swipes take the upstream batch path.

Important consequences:

- Learning normally occurs only when the upstream history gateway permits it.
- Final composing text sent without a separator is not guaranteed to reach this learning hook; `finishInput()` calls upstream statistics hooks that are currently empty.
- Manual picks receive their extra pick learning later through `StatsUtils`; that ordering is separate from commit journaling.
- Smart chips use a separate direct editor-commit path.
- Next-word cache hits and internal autocorrect prediction queries make global “last suggestion query” state unsuitable as commit provenance.

**Performance and threading assessment**

- `params` is already `@Volatile`, and `RankingParams` is immutable. I did **not** find the suggested unsafe `params` publication bug.
- Public PersonalMemory map/index access is generally synchronized. I did **not** establish a deterministic lock-order deadlock.
- However, `writeTo()` holds the memory monitor while writing through `GZIPOutputStream`. Compression therefore occurs under the lock needed by main-thread learning and suggestion lookups.
- Pruning sorts large collections under that same monitor.
- Prefix completion scans and sorts every matching learned word; next-word selection scans and sorts all eligible followers. The indexes help, but these are not constant-time lookups.
- A personal glide decoder can be rebuilt on the suggestion thread after 25 changes.
- The new dictionary enumeration holds a read lock for the full enumeration, which can delay dictionary closing during subtype/reload operations.
- Nightly tuning evaluates up to 31 settings over eligible events and candidates, with repeated synchronized multiplier calls. Its actual Fold runtime and peak heap remain unverified.
- `TypingStats.latest()` returns mutable `WeekStats` objects after releasing the lock. Return immutable snapshots before treating UI reads as a coherent statistics snapshot.

**Security and Android assessment**

- The in-process `dataKey()` and `keystoreKey()` synchronization addresses the ordinary creation race in this single-process manifest.
- The cached data key is global rather than keyed by storage directory. That should be corrected if storage generations or explicit CE/DE contexts are introduced.
- Failed decryption must never trigger replacement of the only surviving encrypted data; KB-03 is central here.
- `setUnlockedDeviceRequired(false)` is reasonable for unattended work while the screen is locked, provided private files remain in credential-protected storage and initialization waits for first unlock. It does not mean the data should be readable before first unlock. [Keystore option documentation](https://developer.android.com/reference/android/security/keystore/KeyGenParameterSpec.Builder#setUnlockedDeviceRequired(boolean)).
- Explicitly resolve a credential-protected context for private learning files. The manifest’s `defaultToDeviceProtectedStorage` is documented by AOSP as a system-app facility; its mere presence is not proof that this sideloaded app’s ordinary `filesDir` is DE storage. Verify the actual context/path on the device. [AOSP storage documentation](https://source.android.com/docs/security/features/encryption/file-based#support-direct-boot-in-system-apps).
- Persisting the SAF tree permission is the correct basic approach. Permission acquisition and later revocation/provider failures need handled UI states. A persisted grant does not survive every move or deletion of the selected document. [SAF permission documentation](https://developer.android.com/training/data-storage/shared/documents-files#persist-permissions).
- Snippets are plaintext shared preferences, unlike memory and journal. The UI should say so or snippets should move into encrypted private storage.
- The numeric mask covers contiguous ASCII digit runs; it does not cover spaced/hyphenated account/card numbers or every Unicode digit representation. The email/UPI regex is also a heuristic, not comprehensive sensitive-data detection.
- A fixed package denylist cannot justify “all banking/payment apps are skipped”. Present it as a maintained built-in list plus owner exclusions.
- AES-GCM authenticates backup contents, but parser length/count limits are still required after authentication.
- Six-character backup passwords permit weak owner choices. Encourage a long passphrase and confirmation; do not imply that PBKDF2 makes any six-character password strong.
- `NightlyBackup.run()` deletes today’s existing backup before the replacement is successfully written. Keep the previous successful file until the new file has completed; also remove failed partial documents so retention never counts them as healthy copies.

**UX changes I would make**

- “Forget” currently means “stop suggesting”, while the historical journal remains. Label that action **“Stop suggesting this word”** unless actual deletion is implemented.
- State explicitly that “Forget everything” does not remove existing external backups.
- Describe archive retention accurately.
- Replace “word pairs/triples” with “word sequences”; four-word sequences exist.
- Replace the nightly setting’s “long-press settings to change” wording: the implementation uses a tap/menu.
- Show loading, healthy, recovery-required and last-save/backup-failure states separately. “Open the keyboard once” is not a useful response to a lost key.
- Give backup completion feedback after actual completion.
- Keep Tanglish in Latin letters and preserve the owner’s other stated decisions.

**What I checked and found correct**

- No INTERNET permission is declared in the reviewed main manifest.
- Memory storage uses AES-GCM with fresh random IVs; backup encryption uses a random salt, random IV, PBKDF2-HMAC-SHA256 at 200,000 rounds and AES-GCM.
- The data key is randomly generated and wrapped by the Keystore key.
- Mixed legacy/new journal chunks are attempted with both keys, which supports the intended upgrade path when both keys remain usable.
- Memory serialization accepts the older supported memory version and rebuilds indexes after reading.
- `params`, glide weights and autocorrect offset have volatile publication.
- Password and `IME_FLAG_NO_PERSONALIZED_LEARNING` inputs feed HeliBoard’s incognito state, and `canLearn()` checks that state.
- Month naming uses the phone’s current time zone.
- The main time-unit constants for half-lives, save intervals, tuning windows and job periods are consistent.
- Positive-score multiplier capping and negative-score adjustment are bounded in production. `maxCorrectionBoost` is a useful guard, though it is not proof that autocorrect remains calibrated.
- The two-word phrase rule requires recent repeated evidence and a majority at each step; it is a reasonable conservative heuristic, with limited context because `prev2` and `group` are unused.
- Glide path normalization, doubled-letter handling and apostrophe-free matching are coherent for the intended Latin-letter use.
- The nightly job is persisted, charging/idle constrained, and `RECEIVE_BOOT_COMPLETED` is present.
- SAF tree access is persisted.
- Backup retention selects the latest 30 copies plus monthly representatives; it does not deliberately delete the local forever journal.
- The reduced large-screen resource values are present in portrait and landscape variants. Actual Fold sizing, split layout, floating layout, fold/unfold and accessibility scaling still need device verification.
- The reviewed changes do not alter the permanent signing key.
- The existing pure-model tests cover useful happy paths, but they do not establish crash safety, Keystore recovery, transactional restore, editor-session privacy or real InputLogic provenance.