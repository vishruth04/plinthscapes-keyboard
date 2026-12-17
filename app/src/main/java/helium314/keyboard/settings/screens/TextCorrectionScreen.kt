// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.settings.screens

import android.Manifest
import android.content.Context
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import com.plinthscapes.keyboard.learning.PlinthscapesLearning
import helium314.keyboard.latin.SmartChipSuggestions
import com.plinthscapes.keyboard.learning.PlinthscapesBackup
import com.plinthscapes.keyboard.learning.NightlyBackup
import com.plinthscapes.keyboard.learning.NightlyLog
import com.plinthscapes.keyboard.learning.JournalStore
import helium314.keyboard.settings.dialogs.ThreeButtonAlertDialog
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TextButton
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import helium314.keyboard.keyboard.KeyboardSwitcher
import helium314.keyboard.latin.R
import helium314.keyboard.latin.permissions.PermissionsUtil
import helium314.keyboard.latin.settings.Defaults
import helium314.keyboard.latin.settings.Settings
import helium314.keyboard.latin.utils.JniUtils
import helium314.keyboard.latin.utils.Log
import helium314.keyboard.latin.utils.ToolbarMode
import helium314.keyboard.latin.utils.getActivity
import helium314.keyboard.latin.utils.prefs
import helium314.keyboard.latin.utils.NextScreenIcon
import helium314.keyboard.settings.SearchSettingsScreen
import helium314.keyboard.settings.Setting
import helium314.keyboard.settings.SettingsActivity
import helium314.keyboard.settings.SettingsDestination
import helium314.keyboard.settings.SettingsWithoutKey
import helium314.keyboard.latin.utils.Theme
import helium314.keyboard.settings.dialogs.ConfirmationDialog
import helium314.keyboard.settings.initPreview
import helium314.keyboard.settings.preferences.Preference
import helium314.keyboard.settings.preferences.SwitchPreference
import helium314.keyboard.settings.preferences.SwitchPreferenceWithEmojiDictWarning
import helium314.keyboard.latin.utils.previewDark
import androidx.core.content.edit
import helium314.keyboard.keyboard.internal.PopupKeySpec
import helium314.keyboard.settings.preferences.SliderPreference
import helium314.keyboard.settings.preferences.TextInputPreference

@Composable
fun TextCorrectionScreen(
    onClickBack: () -> Unit,
) {
    val prefs = LocalContext.current.prefs()
    val b = (LocalContext.current.getActivity() as? SettingsActivity)?.prefChanged?.collectAsState()
    if ((b?.value ?: 0) < 0)
        Log.v("irrelevant", "stupid way to trigger recomposition on preference change")
    val autocorrectEnabled = prefs.getBoolean(Settings.PREF_AUTO_CORRECTION, Defaults.PREF_AUTO_CORRECTION)
    val suggestionsVisible = Settings.readToolbarMode(prefs).let { it == ToolbarMode.SUGGESTION_STRIP || it == ToolbarMode.EXPANDABLE }
    val suggestionsEnabled = suggestionsVisible && prefs.getBoolean(Settings.PREF_SHOW_SUGGESTIONS, Defaults.PREF_SHOW_SUGGESTIONS)
    val gestureEnabled = helium314.keyboard.latin.GlideTyping.isAvailable() && prefs.getBoolean(Settings.PREF_GESTURE_INPUT, Defaults.PREF_GESTURE_INPUT)
    val items = listOf(
        SettingsWithoutKey.EDIT_PERSONAL_DICTIONARY,
        R.string.settings_category_correction,
        Settings.PREF_BLOCK_POTENTIALLY_OFFENSIVE,
        Settings.PREF_AUTO_CORRECTION,
        if (autocorrectEnabled) Settings.PREF_MORE_AUTO_CORRECTION else null,
        if (autocorrectEnabled) Settings.PREF_AUTOCORRECT_SHORTCUTS else null,
        if (autocorrectEnabled) Settings.PREF_AUTOCORRECT_CAPITALIZED_SUGGESTION else null,
        if (autocorrectEnabled) Settings.PREF_AUTO_CORRECT_CONFIDENCE else null,
        if (autocorrectEnabled) Settings.PREF_BACKSPACE_REVERTS_AUTOCORRECT else null,
        Settings.PREF_AUTO_CAP,
        R.string.settings_category_space,
        Settings.PREF_KEY_USE_DOUBLE_SPACE_PERIOD,
        Settings.PREF_AUTOSPACE_AFTER_PUNCTUATION,
        Settings.PREF_AUTOSPACE_AFTER_SUGGESTION,
        if (gestureEnabled) Settings.PREF_AUTOSPACE_BEFORE_GESTURE_TYPING else null,
        if (gestureEnabled) Settings.PREF_AUTOSPACE_AFTER_GESTURE_TYPING else null,
        Settings.PREF_SHIFT_REMOVES_AUTOSPACE,
        R.string.settings_category_suggestions,
        if (suggestionsVisible) Settings.PREF_SHOW_SUGGESTIONS else null,
        if (suggestionsEnabled) Settings.PREF_ALWAYS_SHOW_SUGGESTIONS else null,
        if (suggestionsEnabled && prefs.getBoolean(Settings.PREF_ALWAYS_SHOW_SUGGESTIONS, Defaults.PREF_ALWAYS_SHOW_SUGGESTIONS))
            Settings.PREF_ALWAYS_SHOW_SUGGESTIONS_EXCEPT_WEB_TEXT else null,
        if (suggestionsEnabled) Settings.PREF_CENTER_SUGGESTION_TEXT_TO_ENTER else null,
        if (suggestionsEnabled || autocorrectEnabled) Settings.PREF_SUGGEST_EMOJIS else null,
        if (suggestionsEnabled || autocorrectEnabled) Settings.PREF_INLINE_EMOJI_SEARCH else null,
        Settings.PREF_KEY_USE_PERSONALIZED_DICTS,
        if (prefs.getBoolean(Settings.PREF_KEY_USE_PERSONALIZED_DICTS, Defaults.PREF_KEY_USE_PERSONALIZED_DICTS))
            PlinthscapesLearning.PREF_ENABLED else null,
        if (prefs.getBoolean(Settings.PREF_KEY_USE_PERSONALIZED_DICTS, Defaults.PREF_KEY_USE_PERSONALIZED_DICTS))
            PREF_PLINTHSCAPES_MY_TYPING else null,
        if (prefs.getBoolean(Settings.PREF_KEY_USE_PERSONALIZED_DICTS, Defaults.PREF_KEY_USE_PERSONALIZED_DICTS))
            PREF_CLEAR_PLINTHSCAPES_MEMORY else null,
        SmartChipSuggestions.PREF_SMART_CHIPS,
        SmartChipSuggestions.PREF_SNIPPETS,
        PREF_PLINTHSCAPES_TANGLISH,
        if (prefs.getBoolean(Settings.PREF_KEY_USE_PERSONALIZED_DICTS, Defaults.PREF_KEY_USE_PERSONALIZED_DICTS))
            PlinthscapesLearning.PREF_NEVER_LEARN_APPS else null,
        if (prefs.getBoolean(Settings.PREF_KEY_USE_PERSONALIZED_DICTS, Defaults.PREF_KEY_USE_PERSONALIZED_DICTS))
            PlinthscapesLearning.PREF_JOURNAL_PAUSED else null,
        if (prefs.getBoolean(Settings.PREF_KEY_USE_PERSONALIZED_DICTS, Defaults.PREF_KEY_USE_PERSONALIZED_DICTS))
            NightlyBackup.PREF_FOLDER else null,
        if (prefs.getBoolean(Settings.PREF_KEY_USE_PERSONALIZED_DICTS, Defaults.PREF_KEY_USE_PERSONALIZED_DICTS))
            PREF_PLINTHSCAPES_BACKUP else null,
        if (prefs.getBoolean(Settings.PREF_KEY_USE_PERSONALIZED_DICTS, Defaults.PREF_KEY_USE_PERSONALIZED_DICTS))
            PREF_PLINTHSCAPES_RESTORE else null,
        Settings.PREF_BIGRAM_PREDICTIONS,
        Settings.PREF_SUGGEST_PUNCTUATION,
        if (prefs.getBoolean(Settings.PREF_SUGGEST_PUNCTUATION, Defaults.PREF_SUGGEST_PUNCTUATION))
            Settings.PREF_PUNCTUATION_SUGGESTIONS else null,
        Settings.PREF_SUGGEST_CLIPBOARD_CONTENT,
        Settings.PREF_USE_CONTACTS,
        Settings.PREF_USE_APPS,
        if (prefs.getBoolean(Settings.PREF_KEY_USE_PERSONALIZED_DICTS, Defaults.PREF_KEY_USE_PERSONALIZED_DICTS))
            Settings.PREF_ADD_TO_PERSONAL_DICTIONARY else null,
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
            Settings.PREF_SPELLCHECK_SUGGEST else null,
    )
    SearchSettingsScreen(
        onClickBack = onClickBack,
        title = stringResource(R.string.settings_screen_correction),
        settings = items
    )
}

fun createCorrectionSettings(context: Context) = listOf(
    Setting(context, SettingsWithoutKey.EDIT_PERSONAL_DICTIONARY, R.string.edit_personal_dictionary) {
        Preference(
            name = stringResource(R.string.edit_personal_dictionary),
            onClick = { SettingsDestination.navigateTo(SettingsDestination.PersonalDictionaries) },
        ) { NextScreenIcon() }
    },
    Setting(context, Settings.PREF_BLOCK_POTENTIALLY_OFFENSIVE,
        R.string.prefs_block_potentially_offensive_title, R.string.prefs_block_potentially_offensive_summary
    ) {
        SwitchPreference(it, Defaults.PREF_BLOCK_POTENTIALLY_OFFENSIVE)
    },
    Setting(context, Settings.PREF_AUTO_CORRECTION,
        R.string.autocorrect, R.string.auto_correction_summary
    ) {
        SwitchPreference(it, Defaults.PREF_AUTO_CORRECTION)
    },
    Setting(context, Settings.PREF_MORE_AUTO_CORRECTION,
        R.string.more_autocorrect, R.string.more_autocorrect_summary
    ) {
        SwitchPreference(it, Defaults.PREF_MORE_AUTO_CORRECTION)
    },
    Setting(context, Settings.PREF_AUTOCORRECT_SHORTCUTS,
        R.string.auto_correct_shortcuts, R.string.auto_correct_shortcuts_summary
    ) {
        SwitchPreference(it, Defaults.PREF_AUTOCORRECT_SHORTCUTS)
    },
    Setting(context, Settings.PREF_AUTOCORRECT_CAPITALIZED_SUGGESTION,
        R.string.auto_correct_capitalized_suggestions, R.string.auto_correct_capitalized_suggestions_description
    ) {
        SwitchPreference(it, Defaults.PREF_AUTOCORRECT_CAPITALIZED_SUGGESTION)
    },
    Setting(context, Settings.PREF_AUTO_CORRECT_CONFIDENCE, R.string.auto_correction_confidence) { setting ->
        SliderPreference(
            name = setting.title,
            key = setting.key,
            default = Defaults.PREF_AUTO_CORRECT_CONFIDENCE,
            range = 0f..1f,
            description = {
                val text = when (it) {
                    in 0f..0.40f -> stringResource(R.string.auto_correction_threshold_mode_modest)
                    in 0f..0.80f -> stringResource(R.string.auto_correction_threshold_mode_aggressive)
                    else -> stringResource(R.string.auto_correction_threshold_mode_very_aggressive)
                }
                "${(it * 1000).toInt().toFloat() / 1000} ($text)"
            }
        )
    },
    Setting(context, Settings.PREF_BACKSPACE_REVERTS_AUTOCORRECT, R.string.backspace_reverts_autocorrect) {
        SwitchPreference(it, Defaults.PREF_BACKSPACE_REVERTS_AUTOCORRECT)
    },
    Setting(context, Settings.PREF_AUTO_CAP,
        R.string.auto_cap, R.string.auto_cap_summary
    ) {
        SwitchPreference(it, Defaults.PREF_AUTO_CAP)
    },
    Setting(context, Settings.PREF_KEY_USE_DOUBLE_SPACE_PERIOD,
        R.string.use_double_space_period, R.string.use_double_space_period_summary
    ) {
        SwitchPreference(it, Defaults.PREF_KEY_USE_DOUBLE_SPACE_PERIOD)
    },
    Setting(context, Settings.PREF_AUTOSPACE_AFTER_PUNCTUATION,
        R.string.autospace_after_punctuation, R.string.autospace_after_punctuation_summary
    ) {
        SwitchPreference(it, Defaults.PREF_AUTOSPACE_AFTER_PUNCTUATION)
    },
    Setting(context, Settings.PREF_AUTOSPACE_AFTER_SUGGESTION, R.string.autospace_after_suggestion) {
        SwitchPreference(it, Defaults.PREF_AUTOSPACE_AFTER_SUGGESTION)
    },
    Setting(context, Settings.PREF_AUTOSPACE_AFTER_GESTURE_TYPING, R.string.autospace_after_gesture_typing) {
        SwitchPreference(it, Defaults.PREF_AUTOSPACE_AFTER_GESTURE_TYPING)
    },
    Setting(context, Settings.PREF_AUTOSPACE_BEFORE_GESTURE_TYPING, R.string.autospace_before_gesture_typing) {
        SwitchPreference(it, Defaults.PREF_AUTOSPACE_BEFORE_GESTURE_TYPING)
    },
    Setting(context, Settings.PREF_SHIFT_REMOVES_AUTOSPACE, R.string.shift_removes_autospace, R.string.shift_removes_autospace_summary) {
        SwitchPreference(it, Defaults.PREF_SHIFT_REMOVES_AUTOSPACE)
    },
    Setting(context, Settings.PREF_SHOW_SUGGESTIONS,
        R.string.prefs_show_suggestions, R.string.prefs_show_suggestions_summary
    ) {
        SwitchPreference(it, Defaults.PREF_SHOW_SUGGESTIONS)
    },
    Setting(context, Settings.PREF_ALWAYS_SHOW_SUGGESTIONS,
        R.string.prefs_always_show_suggestions, R.string.prefs_always_show_suggestions_summary
    ) {
        SwitchPreference(it, Defaults.PREF_ALWAYS_SHOW_SUGGESTIONS)
    },
    Setting(context, Settings.PREF_ALWAYS_SHOW_SUGGESTIONS_EXCEPT_WEB_TEXT,
        R.string.prefs_always_show_suggestions_except_web_text, R.string.prefs_always_show_suggestions_except_web_text_summary
    ) {
        SwitchPreference(it, Defaults.PREF_ALWAYS_SHOW_SUGGESTIONS_EXCEPT_WEB_TEXT)
    },
    Setting(context, Settings.PREF_KEY_USE_PERSONALIZED_DICTS,
        R.string.use_personalized_dicts, R.string.use_personalized_dicts_summary
    ) { setting ->
        var showConfirmDialog by rememberSaveable { mutableStateOf(false) }
        SwitchPreference(setting, Defaults.PREF_KEY_USE_PERSONALIZED_DICTS,
            allowCheckedChange = {
                showConfirmDialog = !it
                it
            }
        )
        if (showConfirmDialog) {
            val prefs = LocalContext.current.prefs()
            ConfirmationDialog(
                onDismissRequest = { showConfirmDialog = false },
                onConfirmed = {
                    prefs.edit { putBoolean(setting.key, false) }
                },
                content = { Text(stringResource(R.string.disable_personalized_dicts_message)) }
            )
        }

    },
    Setting(context, PlinthscapesLearning.PREF_ENABLED,
        R.string.plinthscapes_memory, R.string.plinthscapes_memory_summary
    ) {
        SwitchPreference(it, PlinthscapesLearning.DEFAULT_ENABLED)
    },
    Setting(context, PREF_PLINTHSCAPES_MY_TYPING, R.string.plinthscapes_my_typing, R.string.plinthscapes_my_typing_summary) { setting ->
        var show by rememberSaveable { mutableStateOf(false) }
        Preference(name = setting.title, description = setting.description, onClick = { show = true })
        if (show) MyTypingDialog(onDismiss = { show = false })
    },
    Setting(context, SmartChipSuggestions.PREF_SMART_CHIPS, R.string.plinthscapes_smart_chips, R.string.plinthscapes_smart_chips_summary) {
        SwitchPreference(it, true)
    },
    Setting(context, SmartChipSuggestions.PREF_SNIPPETS, R.string.plinthscapes_snippets, R.string.plinthscapes_snippets_summary) { setting ->
        var show by rememberSaveable { mutableStateOf(false) }
        Preference(name = setting.title, description = setting.description, onClick = { show = true })
        if (show) SnippetsDialog(onDismiss = { show = false })
    },
    Setting(context, PREF_PLINTHSCAPES_TANGLISH, R.string.plinthscapes_tanglish, R.string.plinthscapes_tanglish_summary) {
        SwitchPreference(it, true)
    },
    Setting(context, PlinthscapesLearning.PREF_NEVER_LEARN_APPS, R.string.plinthscapes_never_learn, R.string.plinthscapes_never_learn_summary) { setting ->
        var show by rememberSaveable { mutableStateOf(false) }
        Preference(name = setting.title, description = setting.description, onClick = { show = true })
        if (show) TextListDialog(PlinthscapesLearning.PREF_NEVER_LEARN_APPS, R.string.plinthscapes_never_learn, R.string.plinthscapes_never_learn_help,
            onDismiss = { show = false })
    },
    Setting(context, PlinthscapesLearning.PREF_JOURNAL_PAUSED, R.string.plinthscapes_journal_paused, R.string.plinthscapes_journal_paused_summary) {
        SwitchPreference(it, false)
    },
    Setting(context, NightlyBackup.PREF_FOLDER, R.string.plinthscapes_nightly_backup) { setting ->
        NightlyBackupPreference(setting)
    },
    Setting(context, PREF_PLINTHSCAPES_BACKUP, R.string.plinthscapes_backup, R.string.plinthscapes_backup_summary) { setting ->
        BackupPreference(setting)
    },
    Setting(context, PREF_PLINTHSCAPES_RESTORE, R.string.plinthscapes_restore, R.string.plinthscapes_restore_summary) { setting ->
        RestorePreference(setting)
    },
    Setting(context, PREF_CLEAR_PLINTHSCAPES_MEMORY, R.string.plinthscapes_memory_clear) { setting ->
        var showConfirmDialog by rememberSaveable { mutableStateOf(false) }
        var words by remember { mutableStateOf(PlinthscapesLearning.memory.wordCount) }
        var phrases by remember { mutableStateOf(PlinthscapesLearning.memory.sequenceCount) }
        val ctx = LocalContext.current
        Preference(
            name = setting.title,
            description = PlinthscapesLearning.problem?.let { stringResource(R.string.plinthscapes_memory_problem, it) }
                ?: stringResource(R.string.plinthscapes_memory_clear_summary, words, phrases),
            onClick = { showConfirmDialog = true }
        )
        if (showConfirmDialog) {
            ConfirmationDialog(
                onDismissRequest = { showConfirmDialog = false },
                onConfirmed = {
                    helium314.keyboard.latin.MemorySuggestions.forgetEverything(ctx) { ok ->
                        toast(ctx, if (ok) R.string.plinthscapes_memory_cleared else R.string.plinthscapes_memory_clear_failed)
                    }
                    words = 0
                    phrases = 0
                },
                content = { Text(stringResource(R.string.plinthscapes_memory_clear_message)) }
            )
        }
    },
    Setting(context, Settings.PREF_BIGRAM_PREDICTIONS,
        R.string.bigram_prediction, R.string.bigram_prediction_summary
    ) {
        SwitchPreference(it, Defaults.PREF_BIGRAM_PREDICTIONS) { KeyboardSwitcher.getInstance().setThemeNeedsReload() }
    },
    Setting(context, Settings.PREF_SUGGEST_PUNCTUATION, R.string.suggest_punctuation, R.string.suggest_punctuation_summary
    ) {
        SwitchPreference(it, Defaults.PREF_SUGGEST_PUNCTUATION) { KeyboardSwitcher.getInstance().setThemeNeedsReload() }
    },
    Setting(context, Settings.PREF_PUNCTUATION_SUGGESTIONS, R.string.custom_punctuation_suggestions) { setting ->
        val defaultSpecs = PopupKeySpec.splitKeySpecs(stringResource(R.string.suggested_punctuations))
            ?.joinToString(" ") { if (it.length > 1 && it.startsWith('\\')) it.substring(1) else it }
        TextInputPreference(setting, defaultSpecs ?: "")
    },
    Setting(context, Settings.PREF_CENTER_SUGGESTION_TEXT_TO_ENTER,
        R.string.center_suggestion_text_to_enter, R.string.center_suggestion_text_to_enter_summary
    ) {
        SwitchPreference(it, Defaults.PREF_CENTER_SUGGESTION_TEXT_TO_ENTER)
    },
    Setting(context, Settings.PREF_SUGGEST_CLIPBOARD_CONTENT,
        R.string.suggest_clipboard_content, R.string.suggest_clipboard_content_summary
    ) {
        SwitchPreference(it, Defaults.PREF_SUGGEST_CLIPBOARD_CONTENT)
    },
    Setting(context, Settings.PREF_USE_CONTACTS,
        R.string.use_contacts_dict, R.string.use_contacts_dict_summary
    ) { setting ->
        val activity = LocalContext.current.getActivity() ?: return@Setting
        var granted by remember { mutableStateOf(PermissionsUtil.checkAllPermissionsGranted(activity, Manifest.permission.READ_CONTACTS)) }
        val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
            granted = it
            if (granted)
                activity.prefs().edit { putBoolean(setting.key, true) }
        }
        SwitchPreference(setting, Defaults.PREF_USE_CONTACTS,
            allowCheckedChange = {
                if (it && !granted) {
                    launcher.launch(Manifest.permission.READ_CONTACTS)
                    false
                } else true
            }
        )
    },
    Setting(context, Settings.PREF_USE_APPS,
        R.string.use_apps_dict, R.string.use_apps_dict_summary
    ) { setting ->
        SwitchPreference(setting, Defaults.PREF_USE_APPS)
    },
    Setting(
        context, Settings.PREF_SUGGEST_EMOJIS, R.string.suggest_emojis, R.string.suggest_emojis_summary
    ) {
        SwitchPreferenceWithEmojiDictWarning(it, Defaults.PREF_SUGGEST_EMOJIS)
    },
    Setting(
        context, Settings.PREF_INLINE_EMOJI_SEARCH, R.string.inline_emoji_search, R.string.inline_emoji_search_summary) {
        SwitchPreferenceWithEmojiDictWarning(it, Defaults.PREF_INLINE_EMOJI_SEARCH)
    },
    Setting(context, Settings.PREF_ADD_TO_PERSONAL_DICTIONARY,
        R.string.add_to_personal_dictionary, R.string.add_to_personal_dictionary_summary
    ) {
        SwitchPreference(it, Defaults.PREF_ADD_TO_PERSONAL_DICTIONARY)
    },
    Setting(context, Settings.PREF_SPELLCHECK_SUGGEST,
        R.string.spell_check_suggestions, R.string.spell_check_suggestions_summary
    ) {
        SwitchPreference(it, Defaults.PREF_SPELLCHECK_SUGGEST)
    },
)

@Preview
@Composable
private fun PreferencePreview() {
    initPreview(LocalContext.current)
    Theme(previewDark) {
        Surface {
            TextCorrectionScreen {  }
        }
    }
}

private const val PREF_CLEAR_PLINTHSCAPES_MEMORY = "plinthscapes_memory_clear"
private const val PREF_PLINTHSCAPES_MY_TYPING = "plinthscapes_my_typing"
private const val PREF_PLINTHSCAPES_BACKUP = "plinthscapes_backup"
private const val PREF_PLINTHSCAPES_TANGLISH = "plinthscapes_tanglish"
private const val PREF_PLINTHSCAPES_RESTORE = "plinthscapes_restore"
@Composable
private fun HowItsDoing() {
    val ctx = LocalContext.current
    fun pct(v: Double) = if (v.isNaN()) "–" else "${Math.round(v * 100)}%"
    Column(Modifier.padding(bottom = 12.dp)) {
        Text(stringResource(R.string.plinthscapes_how_its_doing), style = MaterialTheme.typography.titleSmall)
        Text(stringResource(R.string.plinthscapes_how_header), style = MaterialTheme.typography.bodySmall)
        PlinthscapesLearning.stats.latest(6).forEach { w ->
            Text("${w.weekStart} · ${pct(w.keystrokesSaved)} · ${pct(w.suggestionTaken)} · ${pct(w.firstSuggestionRight)} · ${pct(w.autocorrectUndone)} · ${pct(w.swipeFirstRight)}",
                style = MaterialTheme.typography.bodySmall)
        }
        val j = PlinthscapesLearning.journal()
        if (j != null) Text(stringResource(R.string.plinthscapes_journal_size, j.months().size,
            android.text.format.Formatter.formatShortFileSize(ctx, j.sizeBytes()), PlinthscapesLearning.memory.archivedCount),
            style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 4.dp))
        Text(stringResource(R.string.plinthscapes_self_tuning), style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 8.dp))
        NightlyLog.read(ctx).take(6).forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
        TextButton(onClick = {
            toast(ctx, if (PlinthscapesLearning.undoLastTuning(ctx)) R.string.plinthscapes_undo_tuning_done else R.string.plinthscapes_undo_tuning_none)
        }) { Text(stringResource(R.string.plinthscapes_undo_tuning)) }
    }
}

@Composable
private fun NightlyBackupPreference(setting: Setting) {
    val ctx = LocalContext.current
    var configured by remember { mutableStateOf(NightlyBackup.isConfigured(ctx)) }
    var pickedFolder by remember { mutableStateOf<android.net.Uri?>(null) }
    var showMenu by rememberSaveable { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            ctx.contentResolver.takePersistableUriPermission(uri,
                android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            pickedFolder = uri
        }
    }
    val last = ctx.prefs().getLong(NightlyBackup.PREF_LAST_BACKUP, 0L)
    val lastText = if (last == 0L) stringResource(R.string.plinthscapes_never)
        else java.time.Instant.ofEpochSecond(last).atZone(java.time.ZoneId.systemDefault()).toLocalDateTime().withSecond(0).withNano(0).toString().replace('T', ' ')
    Preference(
        name = setting.title,
        description = if (configured) stringResource(R.string.plinthscapes_nightly_backup_on, lastText) else stringResource(R.string.plinthscapes_nightly_backup_off),
        onClick = {
            if (!PlinthscapesLearning.isReady) toast(ctx, R.string.plinthscapes_memory_not_ready)
            else if (configured) showMenu = true else launcher.launch(null)
        }
    )
    if (showMenu) ThreeButtonAlertDialog(
        onDismissRequest = { showMenu = false },
        onConfirmed = {
            PlinthscapesLearning.runNightlyNow(ctx) { }
            toast(ctx, R.string.plinthscapes_nightly_running)
        },
        confirmButtonText = stringResource(R.string.plinthscapes_nightly_backup_now),
        neutralButtonText = stringResource(R.string.plinthscapes_nightly_backup_change),
        onNeutral = { launcher.launch(null) },
        title = { Text(setting.title) },
        content = {
            Column {
                NightlyLog.read(ctx).take(5).forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
                TextButton(onClick = { NightlyBackup.turnOff(ctx); configured = false; showMenu = false }) {
                    Text(stringResource(R.string.plinthscapes_nightly_backup_off_button))
                }
            }
        },
    )
    val folder = pickedFolder
    if (folder != null) PasswordDialog(R.string.plinthscapes_nightly_backup, onDismiss = { pickedFolder = null }) { pw ->
        pickedFolder = null
        NightlyBackup.configure(ctx, folder, pw)
        pw.fill(' ')
        configured = true
        PlinthscapesLearning.runNightlyNow(ctx) { }
        toast(ctx, R.string.plinthscapes_nightly_running)
    }
}

private const val TAMIL_SECTION = "\n\u0000TAMIL\n"

/** Saved snippets: one "name = text" per line; typing name= shows the text. */
@Composable
private fun SnippetsDialog(onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    var text by remember { mutableStateOf(ctx.prefs().getString(SmartChipSuggestions.PREF_SNIPPETS, "") ?: "") }
    ThreeButtonAlertDialog(
        onDismissRequest = onDismiss,
        onConfirmed = { ctx.prefs().edit { putString(SmartChipSuggestions.PREF_SNIPPETS, text.trim()) } },
        title = { Text(stringResource(R.string.plinthscapes_snippets)) },
        content = {
            Column {
                Text(stringResource(R.string.plinthscapes_snippets_help), style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(value = text, onValueChange = { text = it }, minLines = 5, maxLines = 12,
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
            }
        },
        confirmButtonText = stringResource(R.string.plinthscapes_save),
    )
}

@Composable
private fun TextListDialog(key: String, titleRes: Int, helpRes: Int, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    var text by remember { mutableStateOf(ctx.prefs().getString(key, "") ?: "") }
    ThreeButtonAlertDialog(
        onDismissRequest = onDismiss,
        onConfirmed = { ctx.prefs().edit { putString(key, text.trim()) } },
        title = { Text(stringResource(titleRes)) },
        content = {
            Column {
                Text(stringResource(helpRes), style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(value = text, onValueChange = { text = it }, minLines = 4, maxLines = 12,
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
            }
        },
        confirmButtonText = stringResource(R.string.plinthscapes_save),
    )
}

@Composable
private fun PasswordDialog(titleRes: Int, onDismiss: () -> Unit, onPassword: (CharArray) -> Unit) {
    var pw by remember { mutableStateOf("") }
    ThreeButtonAlertDialog(
        onDismissRequest = onDismiss,
        onConfirmed = { onPassword(pw.toCharArray()) },
        checkOk = { pw.length >= PlinthscapesBackup.MIN_PASSWORD },
        title = { Text(stringResource(titleRes)) },
        content = {
            Column {
                Text(stringResource(R.string.plinthscapes_password_help), style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(value = pw, onValueChange = { pw = it }, singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
            }
        },
    )
}

private fun toast(ctx: Context, res: Int) = android.widget.Toast.makeText(ctx, res, android.widget.Toast.LENGTH_LONG).show()

@Composable
private fun BackupPreference(setting: Setting) {
    val ctx = LocalContext.current
    var askPassword by rememberSaveable { mutableStateOf(false) }
    var password by remember { mutableStateOf<CharArray?>(null) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val pw = password ?: return@rememberLauncherForActivityResult
        password = null
        if (uri == null) { pw.fill(' '); return@rememberLauncherForActivityResult }
        val snippets = ctx.prefs().getString(SmartChipSuggestions.PREF_SNIPPETS, "") ?: ""
        toast(ctx, R.string.plinthscapes_backup_working)
        // the heavy work (password check, encryption, writing) runs in the background; the message comes when it is done
        PlinthscapesLearning.backupAsync(ctx, { ctx.contentResolver.openOutputStream(uri)!! }, pw, snippets) { err ->
            if (err == null) toast(ctx, R.string.plinthscapes_backup_done)
            else {
                Log.w("PlinthscapesBackup", "backup failed", err)
                runCatching { android.provider.DocumentsContract.deleteDocument(ctx.contentResolver, uri) }
                toast(ctx, R.string.plinthscapes_backup_failed)
            }
        }
    }
    Preference(name = setting.title, description = setting.description, onClick = {
        if (!PlinthscapesLearning.isReady) toast(ctx, R.string.plinthscapes_memory_not_ready) else askPassword = true
    })
    if (askPassword) PasswordDialog(R.string.plinthscapes_backup, onDismiss = { askPassword = false }) { pw ->
        password = pw
        launcher.launch("plinthscapes-keyboard-backup-${java.time.LocalDate.now()}.pskb")
    }
}

@Composable
private fun RestorePreference(setting: Setting) {
    val ctx = LocalContext.current
    var file by remember { mutableStateOf<android.net.Uri?>(null) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> file = uri }
    Preference(name = setting.title, description = setting.description, onClick = {
        if (!PlinthscapesLearning.isReady) toast(ctx, R.string.plinthscapes_memory_not_ready) else launcher.launch(arrayOf("*/*"))
    })
    val uri = file
    if (uri != null) PasswordDialog(R.string.plinthscapes_restore, onDismiss = { file = null }) { pw ->
        file = null
        toast(ctx, R.string.plinthscapes_restore_working)
        // read and checked in the background; the memory is only replaced once the whole file has been read correctly
        PlinthscapesLearning.restoreAsync(ctx, { ctx.contentResolver.openInputStream(uri)!! }, pw) { result, err ->
            when {
                result != null -> {
                    // backups from 0.3 may carry an old Tamil section; a backup without snippets keeps the current ones
                    val snippets = result.snippets?.substringBefore(TAMIL_SECTION)
                    if (!snippets.isNullOrBlank()) ctx.prefs().edit { putString(SmartChipSuggestions.PREF_SNIPPETS, snippets) }
                    helium314.keyboard.latin.MemorySuggestions.onMemoryReplaced()
                    toast(ctx, R.string.plinthscapes_restore_done)
                }
                err is PlinthscapesBackup.WrongPassword -> toast(ctx, R.string.plinthscapes_restore_wrong_password)
                else -> {
                    Log.w("PlinthscapesBackup", "restore failed", err)
                    toast(ctx, R.string.plinthscapes_restore_failed)
                }
            }
        }
    }
}

/** "My typing": the words the keyboard has learned, most used first, each with a button to forget it. */
@Composable
private fun MyTypingDialog(onDismiss: () -> Unit) {
    val now = PlinthscapesLearning.nowSeconds()
    var words by remember { mutableStateOf(PlinthscapesLearning.memory.topWords(now, 300)) }
    ConfirmationDialog(
        onDismissRequest = onDismiss,
        onConfirmed = onDismiss,
        confirmButtonText = stringResource(R.string.plinthscapes_close),
        title = { Text(stringResource(R.string.plinthscapes_my_typing)) },
        content = {
            LazyColumn(Modifier.heightIn(max = 480.dp)) {
                item { HowItsDoing() }
                if (words.isEmpty()) item { Text(stringResource(R.string.plinthscapes_my_typing_empty)) }
                item {
                    Text(stringResource(R.string.plinthscapes_my_typing_header, PlinthscapesLearning.memory.wordCount,
                        PlinthscapesLearning.memory.sequenceCount), style = MaterialTheme.typography.bodySmall)
                }
                items(words, key = { it.first }) { (word, uses) ->
                    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(word, Modifier.weight(1f))
                        Text(uses.toString(), style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 8.dp))
                        TextButton(onClick = {
                            helium314.keyboard.latin.MemorySuggestions.blockWord(word)
                            words = words.filter { it.first != word }
                        }) { Text(stringResource(R.string.plinthscapes_forget_word)) }
                    }
                }
            }
        },
    )
}
