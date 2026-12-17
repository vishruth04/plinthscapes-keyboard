/*
 * Plinthscapes Keyboard - "My typing stats": most used words, words per day, favourite phrases, how the learning is doing.
 * Everything shown here is read from the learning memory on this phone; nothing leaves it.
 * SPDX-License-Identifier: GPL-3.0-only
 */
package helium314.keyboard.settings.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.plinthscapes.keyboard.learning.AppGroup
import com.plinthscapes.keyboard.learning.MemorySummary
import com.plinthscapes.keyboard.learning.NightlyLog
import com.plinthscapes.keyboard.learning.PersonalMemory
import com.plinthscapes.keyboard.learning.PhraseStat
import com.plinthscapes.keyboard.learning.PlinthscapesLearning
import com.plinthscapes.keyboard.learning.WeekStats
import com.plinthscapes.keyboard.learning.WordStat
import helium314.keyboard.latin.MemorySuggestions
import helium314.keyboard.latin.R
import helium314.keyboard.settings.SearchScreen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.NumberFormat
import java.time.LocalDate
import java.time.format.TextStyle
import java.util.Locale

private enum class StatsTab(val title: Int) {
    TOP(R.string.plinthscapes_stats_tab_top),
    LATELY(R.string.plinthscapes_stats_tab_lately),
    PHRASES(R.string.plinthscapes_stats_tab_phrases),
    CHAT(R.string.plinthscapes_stats_tab_chat),
    EMAIL(R.string.plinthscapes_stats_tab_email),
    WORK(R.string.plinthscapes_stats_tab_work),
    WEEKS(R.string.plinthscapes_stats_tab_weeks),
}

/** What the screen shows, read in the background so a big memory never makes the screen stutter. */
private class StatsData(
    val summary: MemorySummary,
    val days: List<Pair<LocalDate, Long>>,
    val weeks: List<WeekStats>,
    val words: List<WordStat>,
    val phrases: List<PhraseStat>,
)

private const val LIST_SIZE = 100

private fun loadStats(tab: StatsTab): StatsData {
    val memory = PlinthscapesLearning.memory
    val now = PlinthscapesLearning.nowSeconds()
    val words = when (tab) {
        StatsTab.TOP -> memory.wordStats(now, LIST_SIZE, PersonalMemory.StatOrder.ALL_TIME)
        StatsTab.LATELY -> memory.wordStats(now, LIST_SIZE, PersonalMemory.StatOrder.LATELY)
        StatsTab.CHAT -> memory.wordStats(now, LIST_SIZE, PersonalMemory.StatOrder.ALL_TIME, AppGroup.CHAT)
        StatsTab.EMAIL -> memory.wordStats(now, LIST_SIZE, PersonalMemory.StatOrder.ALL_TIME, AppGroup.EMAIL)
        StatsTab.WORK -> memory.wordStats(now, LIST_SIZE, PersonalMemory.StatOrder.ALL_TIME, AppGroup.WORK)
        else -> emptyList()
    }
    val phrases = if (tab == StatsTab.PHRASES) memory.topPhrases(now, 40) + memory.topPhrases(now, 20, words3 = true) else emptyList()
    return StatsData(memory.summary(), PlinthscapesLearning.stats.lastDays(14), PlinthscapesLearning.stats.latest(12), words,
        phrases.sortedByDescending { it.lately })
}

@Composable
fun MyTypingScreen(onClickBack: () -> Unit) {
    var tab by rememberSaveable { mutableStateOf(StatsTab.TOP) }
    var refresh by remember { mutableIntStateOf(0) }
    var data by remember { mutableStateOf<StatsData?>(null) }
    LaunchedEffect(tab, refresh) {
        data = if (PlinthscapesLearning.isReady) withContext(Dispatchers.Default) { loadStats(tab) } else null
    }
    val stopWord: (String) -> Unit = { w -> MemorySuggestions.blockWord(w); refresh++ }

    SearchScreen(
        onClickBack = onClickBack,
        title = { Text(stringResource(R.string.plinthscapes_stats_title)) },
        filteredItems = { term ->
            if (!PlinthscapesLearning.isReady) emptyList()
            else PlinthscapesLearning.memory.wordStats(PlinthscapesLearning.nowSeconds(), LIST_SIZE, PersonalMemory.StatOrder.ALL_TIME,
                startsWith = term)
        },
        itemContent = { WordRow(null, it, it.count.toLong(), null, stopWord) },
        content = {
            val d = data
            if (d == null) {
                Text(stringResource(if (PlinthscapesLearning.isReady) R.string.plinthscapes_stats_loading else R.string.plinthscapes_memory_not_ready),
                    Modifier.padding(16.dp))
            } else LazyColumn(contentPadding = WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom).asPaddingValues()) {
                item { SummaryCard(d) }
                item { DaysChart(d.days) }
                item {
                    Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        StatsTab.entries.forEach { t ->
                            FilterChip(selected = t == tab, onClick = { tab = t }, label = { Text(stringResource(t.title)) })
                        }
                    }
                }
                when (tab) {
                    StatsTab.WEEKS -> {
                        item { WeeksTable(d.weeks) }
                        item { TuningLog() }
                    }
                    StatsTab.PHRASES -> {
                        item { Hint(R.string.plinthscapes_stats_phrases_hint) }
                        if (d.phrases.isEmpty()) item { Hint(R.string.plinthscapes_my_typing_empty) }
                        val max = d.phrases.maxOfOrNull { it.lately } ?: 1.0
                        itemsIndexed(d.phrases) { i, p -> PhraseRow(i + 1, p, max) }
                    }
                    else -> {
                        item {
                            Hint(when (tab) {
                                StatsTab.LATELY -> R.string.plinthscapes_stats_lately_hint
                                StatsTab.TOP -> R.string.plinthscapes_stats_top_hint
                                else -> R.string.plinthscapes_stats_app_hint
                            })
                        }
                        if (d.words.isEmpty()) item { Hint(R.string.plinthscapes_my_typing_empty) }
                        val max = d.words.maxOfOrNull { if (tab == StatsTab.LATELY) it.lately else it.count.toDouble() } ?: 1.0
                        itemsIndexed(d.words) { i, w ->
                            if (tab == StatsTab.LATELY) WordRow(i + 1, w, Math.round(w.lately), w.lately / max, stopWord, approx = true)
                            else WordRow(i + 1, w, w.count.toLong(), w.count / max, stopWord)
                        }
                    }
                }
            }
        }
    )
}

private inline fun <T> androidx.compose.foundation.lazy.LazyListScope.itemsIndexed(
    list: List<T>, crossinline content: @Composable (Int, T) -> Unit
) = items(list.size) { i -> content(i, list[i]) }

private fun fmt(n: Long): String = NumberFormat.getIntegerInstance().format(n)

@Composable
private fun Hint(text: Int) {
    Text(stringResource(text), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
}

@Composable
private fun SummaryCard(d: StatsData) {
    val s = d.summary
    val week = d.weeks.firstOrNull()
    Card(Modifier.fillMaxWidth().padding(12.dp)) {
        Column(Modifier.padding(16.dp)) {
            Row(Modifier.fillMaxWidth()) {
                BigNumber(fmt(s.wordsTyped), stringResource(R.string.plinthscapes_stats_words_typed), Modifier.weight(1f))
                BigNumber(fmt(s.learnedWords.toLong()), stringResource(R.string.plinthscapes_stats_words_learned), Modifier.weight(1f))
            }
            if (week != null) {
                Spacer(Modifier.height(12.dp))
                Row(Modifier.fillMaxWidth()) {
                    BigNumber(fmt(week.commits), stringResource(R.string.plinthscapes_stats_this_week), Modifier.weight(1f))
                    val pct = week.keystrokesSaved
                    BigNumber(if (pct.isNaN()) "–" else "${Math.round(pct * 100)}%", stringResource(R.string.plinthscapes_stats_keys_saved),
                        Modifier.weight(1f))
                }
                // about 3 letters a second is a typical phone typing speed
                val minutes = week.saved / 3 / 60
                if (minutes > 0) Text(stringResource(R.string.plinthscapes_stats_time_saved, minutes),
                    style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 8.dp))
            }
            val g = s.perGroup
            val total = g.sum()
            if (total > 0) {
                fun share(a: AppGroup) = Math.round(g[a.ordinal] * 100.0 / total)
                Text(stringResource(R.string.plinthscapes_stats_where, share(AppGroup.CHAT), share(AppGroup.EMAIL), share(AppGroup.WORK),
                    share(AppGroup.OTHER)), style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 8.dp))
            }
        }
    }
}

@Composable
private fun BigNumber(value: String, label: String, modifier: Modifier) {
    Column(modifier) {
        Text(value, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
        Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** Words typed per day, last 14 days: one bar per day, today on the right. */
@Composable
private fun DaysChart(days: List<Pair<LocalDate, Long>>) {
    if (days.all { it.second == 0L }) return
    val max = days.maxOf { it.second }.coerceAtLeast(1)
    Column(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
        Text(stringResource(R.string.plinthscapes_stats_per_day), style = MaterialTheme.typography.titleSmall)
        Text(stringResource(R.string.plinthscapes_stats_per_day_max, fmt(max)), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(Modifier.fillMaxWidth().height(96.dp).padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.Bottom) {
            days.forEach { (_, c) ->
                Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.BottomCenter) {
                    val f = (c.toFloat() / max).coerceIn(0f, 1f)
                    Box(Modifier.fillMaxWidth().fillMaxHeight(if (c > 0) f.coerceAtLeast(0.03f) else 0.01f)
                        .clip(RoundedCornerShape(topStart = 3.dp, topEnd = 3.dp))
                        .background(if (c > 0) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant))
                }
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            days.forEach { (d, _) ->
                Text(d.dayOfWeek.getDisplayName(TextStyle.NARROW, Locale.getDefault()), Modifier.weight(1f),
                    style = MaterialTheme.typography.labelSmall, textAlign = TextAlign.Center,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun WordRow(rank: Int?, w: WordStat, value: Long, fraction: Double?, onStop: (String) -> Unit, approx: Boolean = false) {
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 2.dp, bottom = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        if (rank != null) Text("$rank", Modifier.width(36.dp), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Column(Modifier.weight(1f)) {
            Text(w.word, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (fraction != null) Bar(fraction)
        }
        Text((if (approx) "≈" else "") + fmt(value), Modifier.padding(horizontal = 8.dp), style = MaterialTheme.typography.bodyMedium)
        TextButton(onClick = { onStop(w.word) }) { Text(stringResource(R.string.plinthscapes_forget_word), style = MaterialTheme.typography.labelSmall) }
    }
}

@Composable
private fun PhraseRow(rank: Int, p: PhraseStat, max: Double) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("$rank", Modifier.width(36.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Column(Modifier.weight(1f)) {
            Text(p.phrase, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Bar(p.lately / max)
        }
        Text("≈" + fmt(Math.round(p.lately)), Modifier.padding(start = 8.dp), style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun Bar(fraction: Double) {
    Box(Modifier.fillMaxWidth().padding(top = 2.dp).height(4.dp).clip(RoundedCornerShape(2.dp))
        .background(MaterialTheme.colorScheme.surfaceVariant)) {
        Box(Modifier.fillMaxWidth(fraction.toFloat().coerceIn(0.02f, 1f)).fillMaxHeight().background(MaterialTheme.colorScheme.primary))
    }
}

/** Week by week, newest first, with each measure in its own labelled column. */
@Composable
private fun WeeksTable(weeks: List<WeekStats>) {
    fun pct(v: Double) = if (v.isNaN()) "–" else "${Math.round(v * 100)}%"
    Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text(stringResource(R.string.plinthscapes_stats_weeks_hint), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (weeks.isEmpty()) { Text(stringResource(R.string.plinthscapes_my_typing_empty)); return }
        val headers = listOf(R.string.plinthscapes_stats_col_week, R.string.plinthscapes_stats_col_words, R.string.plinthscapes_stats_col_saved,
            R.string.plinthscapes_stats_col_taken, R.string.plinthscapes_stats_col_first, R.string.plinthscapes_stats_col_undone,
            R.string.plinthscapes_stats_col_swipe)
        Row(Modifier.horizontalScroll(rememberScrollState())) {
            val cols = listOf<(WeekStats) -> String>(
                { "${it.weekStart.dayOfMonth} ${it.weekStart.month.getDisplayName(TextStyle.SHORT, Locale.getDefault())}" },
                { fmt(it.commits) }, { pct(it.keystrokesSaved) }, { pct(it.suggestionTaken) }, { pct(it.firstSuggestionRight) },
                { pct(it.autocorrectUndone) }, { pct(it.swipeFirstRight) },
            )
            cols.forEachIndexed { c, value ->
                Column(Modifier.padding(end = 14.dp, top = 8.dp)) {
                    Text(stringResource(headers[c]), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold)
                    weeks.forEach { Text(value(it), style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 4.dp)) }
                }
            }
        }
    }
}

@Composable
private fun TuningLog() {
    val ctx = LocalContext.current
    Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
        val j = PlinthscapesLearning.journal()
        if (j != null) Text(stringResource(R.string.plinthscapes_journal_size, j.months().size,
            android.text.format.Formatter.formatShortFileSize(ctx, j.sizeBytes()), PlinthscapesLearning.memory.archivedCount),
            style = MaterialTheme.typography.bodySmall)
        Text(stringResource(R.string.plinthscapes_self_tuning), style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 8.dp))
        NightlyLog.read(ctx).take(6).forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
        TextButton(onClick = {
            android.widget.Toast.makeText(ctx, if (PlinthscapesLearning.undoLastTuning(ctx)) R.string.plinthscapes_undo_tuning_done
                else R.string.plinthscapes_undo_tuning_none, android.widget.Toast.LENGTH_SHORT).show()
        }) { Text(stringResource(R.string.plinthscapes_undo_tuning)) }
    }
}
