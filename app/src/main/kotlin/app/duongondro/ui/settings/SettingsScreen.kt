package app.duongondro.ui.settings

import android.content.ClipData
import app.duongondro.ui.shownName
import app.duongondro.ui.shownSecondName
import androidx.compose.ui.platform.LocalConfiguration
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import kotlinx.coroutines.delay
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.toClipEntry
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.material3.SwitchDefaults
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import app.duongondro.ui.CardSection
import app.duongondro.ui.ListRow
import app.duongondro.ui.OutlinedAction
import app.duongondro.ui.RowDivider
import app.duongondro.ui.timePickerColors
import app.duongondro.ui.theme.Size
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.duongondro.BuildConfig
import app.duongondro.R
import app.duongondro.core.Catalogue
import app.duongondro.core.TrackedPractice
import app.duongondro.data.CoverBundle
import app.duongondro.model.AppModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import app.duongondro.ui.PracticeName
import app.duongondro.ui.card
import app.duongondro.ui.onboarding.CustomPracticeDialog
import app.duongondro.ui.grouped
import app.duongondro.ui.theme.Space
import app.duongondro.ui.theme.Theme
import kotlinx.coroutines.launch
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import android.icu.text.DisplayContext
import android.icu.text.LocaleDisplayNames
import android.icu.util.ULocale
import java.util.Locale
import app.duongondro.reminders.Reminders
import app.duongondro.reminders.rememberNotificationPermission

/** Settings › General › Language; off hides the row. */
private const val SHOW_LANGUAGE = true

/** The active languages (design: Localisation). Other translations stay in res/ for later. */
internal val LANGUAGES = listOf("en", "pl", "fr", "sk")

@Composable
fun SettingsScreen(
    model: AppModel, openPractices: () -> Unit, openYourData: () -> Unit, openAbout: () -> Unit,
    openSignIn: () -> Unit, openNewAccount: () -> Unit, openRecoveryCode: () -> Unit, openInvite: () -> Unit,
    openPasskeys: () -> Unit = {}, openLanguage: () -> Unit = {}, openFeedback: () -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snapshot by model.snapshot.collectAsStateWithLifecycle()
    var adding by remember { mutableStateOf(false) }
    var coverBundleResult by remember { mutableStateOf<Int?>(null) }
    var coverBundleError by remember { mutableStateOf<String?>(null) }
    val coverBundlePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            try {
                val trackedIds = snapshot.practices.mapTo(HashSet()) { it.id }
                val res = withContext(Dispatchers.IO) {
                    val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                        ?: throw IllegalStateException("Could not open the selected file.")
                    CoverBundle.importZip(context, bytes, trackedIds)
                }
                coverBundleResult = res.imported
            } catch (e: Exception) {
                coverBundleError = e.message ?: e.toString()
            }
        }
    }
    Column(
        Modifier.fillMaxSize().background(Theme.colors.ground).verticalScroll(rememberScrollState())
            .padding(horizontal = Space.xl).padding(top = Space.l, bottom = Space.xl),
        verticalArrangement = Arrangement.spacedBy(Space.l),
    ) {
        Text(stringResource(R.string.settings), style = Theme.type.largeTitle, color = Theme.colors.ink, modifier = Modifier.padding(horizontal = Space.xs))
        CardSection(stringResource(R.string.section_practices)) {
            ListRow(stringResource(R.string.your_practices), detail = "${snapshot.activePractices.size}", chevron = true, onClick = openPractices)
            RowDivider()
            ListRow(stringResource(R.string.add_practice), titleColor = Theme.colors.accent, semibold = true, onClick = { adding = true })
            RowDivider()
            ListRow(stringResource(R.string.cover_bundle_import), titleColor = Theme.colors.accent, onClick = {
                coverBundlePicker.launch(arrayOf("application/zip", "application/octet-stream", "*/*"))
            })
        }

        CardSection(stringResource(R.string.section_general)) {
            // Hidden until the translations exist: only English works so far.
            if (SHOW_LANGUAGE) {
                LanguageRow(openLanguage)
                RowDivider()
            }
            Column(Modifier.fillMaxWidth().padding(horizontal = Space.l, vertical = Space.s)) {
                val size = snapshot.preferences.malaSize
                MalaField(size, resetTo = DEFAULT_MALA.takeIf { size != DEFAULT_MALA }) { v -> model.updatePreferences { it.copy(malaSize = v) } }
            }
            RowDivider()
            ReminderRows(model, snapshot.preferences.reminderMinutes)
            RowDivider()
            UsualTimeRow(model, snapshot.preferences.usualTimeNudge)
            RowDivider()
            SwitchRow(stringResource(R.string.discreet), stringResource(R.string.discreet_detail), snapshot.preferences.discreetNotifications,
                Modifier.padding(horizontal = Space.l, vertical = Space.s)) { v ->
                model.updatePreferences { it.copy(discreetNotifications = v) }
            }
            if (BuildConfig.SIDELOAD_APK) {
                model.updates?.let { updates ->
                    val scope = rememberCoroutineScope()
                    val optedIn by updates.optedIn.collectAsStateWithLifecycle()
                    RowDivider()
                    SwitchRow(
                        stringResource(R.string.check_for_updates),
                        stringResource(R.string.check_for_updates_detail),
                        optedIn,
                        Modifier.padding(horizontal = Space.l, vertical = Space.s),
                    ) { on ->
                        updates.setOptedIn(on)
                        if (on) scope.launch { updates.checkIfDue() }
                    }
                }
            }
        }

        model.accounts?.let { AccountSection(it, openSignIn, openNewAccount, openRecoveryCode, openInvite, openPasskeys) }

        CardSection(stringResource(R.string.section_your_data)) {
            ListRow(stringResource(R.string.export_and_delete), chevron = true, onClick = openYourData)
        }

        AboutSection(model.accounts, openAbout, openFeedback)
    }
    if (adding) AddPracticeDialog(model) { adding = false }
    coverBundleResult?.let { count ->
        AlertDialog(
            onDismissRequest = { coverBundleResult = null },
            title = { Text(stringResource(R.string.cover_bundle_title)) },
            text = {
                Text(
                    if (count > 0) stringResource(R.string.cover_bundle_imported, count)
                    else stringResource(R.string.cover_bundle_empty),
                )
            },
            confirmButton = { TextButton(onClick = { coverBundleResult = null }) { Text(stringResource(R.string.ok)) } },
        )
    }
    coverBundleError?.let { msg ->
        AlertDialog(
            onDismissRequest = { coverBundleError = null },
            title = { Text(stringResource(R.string.import_failed_title)) },
            text = { Text(msg) },
            confirmButton = { TextButton(onClick = { coverBundleError = null }) { Text(stringResource(R.string.ok)) } },
        )
    }
}

/** The practices, with standard Edit mode for reordering and hiding (archiving). */
@Composable
fun PracticeListScreen(model: AppModel, openPractice: (String) -> Unit, openArchived: () -> Unit, back: () -> Unit) {
    val snapshot by model.snapshot.collectAsStateWithLifecycle()
    val active = snapshot.activePractices
    val archivedIds = snapshot.practices.filter { it.archived }.map { it.id }
    var editing by rememberSaveable { mutableStateOf(false) }
    if (active.isEmpty() && editing) editing = false
    Page(
        title = stringResource(R.string.your_practices),
        back = back,
        trailing = if (active.isNotEmpty()) {
            {
                TextButton(onClick = { editing = !editing }) {
                    Text(
                        stringResource(if (editing) R.string.done else R.string.edit),
                        color = Theme.colors.accent,
                    )
                }
            }
        } else null,
    ) {
        CardSection {
            val archived = archivedIds.size
            active.forEachIndexed { i, p ->
                if (i > 0) RowDivider()
                if (editing) {
                    EditPracticeRow(
                        p = p,
                        showReorder = active.size > 1,
                        canMoveUp = i > 0,
                        canMoveDown = i < active.lastIndex,
                        onMoveUp = {
                            val ids = active.map { it.id }.toMutableList()
                            ids[i] = ids[i - 1].also { ids[i - 1] = ids[i] }
                            model.reorder(ids + archivedIds)
                        },
                        onMoveDown = {
                            val ids = active.map { it.id }.toMutableList()
                            ids[i] = ids[i + 1].also { ids[i + 1] = ids[i] }
                            model.reorder(ids + archivedIds)
                        },
                        onArchive = { model.save(p.copy(archived = true)) },
                    )
                } else {
                    PracticeRow(p, openPractice)
                }
            }
            if (archived > 0 && !editing) {
                if (active.isNotEmpty()) RowDivider()
                ListRow(stringResource(R.string.archived_n, archived), chevron = true, onClick = openArchived)
            }
        }
    }
}

@Composable
private fun EditPracticeRow(
    p: TrackedPractice,
    showReorder: Boolean,
    canMoveUp: Boolean,
    canMoveDown: Boolean,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onArchive: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = Size.minTap).padding(start = Space.xs, end = Space.xs, top = Space.xs, bottom = Space.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onArchive) {
            Icon(
                Icons.Filled.Close,
                contentDescription = stringResource(R.string.archive),
                tint = Theme.colors.destructive,
            )
        }
        PracticeName(p.practice, modifier = Modifier.weight(1f))
        if (showReorder) {
            IconButton(onClick = onMoveUp, enabled = canMoveUp) {
                Icon(
                    Icons.Filled.KeyboardArrowUp,
                    contentDescription = stringResource(R.string.move_up),
                    tint = if (canMoveUp) Theme.colors.ink else Theme.colors.muted.copy(alpha = 0.35f),
                )
            }
            IconButton(onClick = onMoveDown, enabled = canMoveDown) {
                Icon(
                    Icons.Filled.KeyboardArrowDown,
                    contentDescription = stringResource(R.string.move_down),
                    tint = if (canMoveDown) Theme.colors.ink else Theme.colors.muted.copy(alpha = 0.35f),
                )
            }
        }
    }
}

@Composable
private fun PracticeRow(p: TrackedPractice, open: (String) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = Size.minTap).clickable { open(p.id) }.padding(horizontal = Space.l, vertical = Space.s),
        verticalAlignment = Alignment.CenterVertically) {
        PracticeName(p.practice, modifier = Modifier.weight(1f))
        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = Theme.colors.muted)
    }
}

/** A title bar with a back arrow, centred title, and optional trailing action (e.g. Edit/Done). */
@Composable
fun TopBar(title: String, back: () -> Unit, trailing: (@Composable () -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().padding(horizontal = Space.xs, vertical = Space.xs), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = back) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.back), tint = Theme.colors.ink)
        }
        Text(title, Modifier.weight(1f), style = Theme.type.button, color = Theme.colors.ink, textAlign = TextAlign.Center, maxLines = 1)
        if (trailing != null) trailing() else Spacer(Modifier.size(Size.minTap))
    }
}

/** A scrolling page on the warm ground under a title bar with a back arrow. */
@Composable
fun Page(title: String, back: () -> Unit, trailing: (@Composable () -> Unit)? = null, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxSize().background(Theme.colors.ground)) {
        TopBar(title, back, trailing)
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = Space.xl).padding(top = Space.s, bottom = Space.xxl),
            verticalArrangement = Arrangement.spacedBy(Space.l),
            content = content,
        )
    }
}

@Composable
fun SectionTitle(text: String) {
    Text(text.uppercase(), style = Theme.type.caps, color = Theme.colors.muted, modifier = Modifier.padding(horizontal = Space.l))
}

@Composable
fun SwitchRow(title: String, detail: String?, checked: Boolean, modifier: Modifier = Modifier, onChange: (Boolean) -> Unit) {
    // The whole row toggles, so the label is a target too and TalkBack reads one control.
    Row(
        modifier.fillMaxWidth().heightIn(min = Size.minTap).toggleable(value = checked, role = Role.Switch, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = Space.m), verticalArrangement = Arrangement.spacedBy(Space.xs)) {
            Text(title, style = Theme.type.body, color = Theme.colors.ink)
            detail?.let { Text(it, style = Theme.type.rowDetail, color = Theme.colors.muted) }
        }
        Switch(checked, onCheckedChange = null, colors = SwitchDefaults.colors(
            checkedTrackColor = Theme.colors.accent, checkedThumbColor = Theme.colors.onAccent, checkedBorderColor = Theme.colors.accent,
            uncheckedTrackColor = Theme.colors.softFill, uncheckedThumbColor = Theme.colors.card, uncheckedBorderColor = Theme.colors.inputBorder))
    }
}

/** The evening streak-at-risk reminder: on or off, and its time. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ReminderRows(model: AppModel, minutes: Int?) {
    val context = LocalContext.current
    var allowed by remember { mutableStateOf(Reminders.canNotify(context)) }
    // Re-checked on return, since the user may change it in system Settings.
    LifecycleResumeEffect(Unit) {
        allowed = Reminders.canNotify(context)
        onPauseOrDispose { }
    }
    val ask = rememberNotificationPermission { allowed = Reminders.canNotify(context) }
    var picking by remember { mutableStateOf(false) }
    SwitchRow(stringResource(R.string.evening_reminder), null, minutes != null, Modifier.padding(horizontal = Space.l)) { on ->
        model.updatePreferences { it.copy(reminderMinutes = if (on) 20 * 60 else null) }
        if (on && !allowed) ask()
    }
    if (minutes != null) {
        val time = LocalTime.of(minutes / 60, minutes % 60)
        RowDivider()
        ListRow(stringResource(R.string.time), detail = DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withLocale(LocalConfiguration.current.locales[0]).format(time), onClick = { picking = true })
        if (!allowed) Text(stringResource(R.string.notifications_off), style = Theme.type.footnote, color = Theme.colors.destructive,
            modifier = Modifier.padding(horizontal = Space.l, vertical = Space.s))
        if (picking) {
            val state = rememberTimePickerState(time.hour, time.minute)
            AlertDialog(
                onDismissRequest = { picking = false },
                text = { TimePicker(state, colors = timePickerColors()) },
                confirmButton = {
                    TextButton(onClick = {
                        picking = false
                        model.updatePreferences { it.copy(reminderMinutes = state.hour * 60 + state.minute) }
                    }) { Text(stringResource(R.string.ok)) }
                },
                dismissButton = { TextButton(onClick = { picking = false }) { Text(stringResource(R.string.cancel)) } },
            )
        }
    }
}

/**
 * "Nudge at my usual time": an hour before each practice's usual logging time,
 * learned on this phone from the last two weeks (iOS's UsualTime). Asks for
 * notifications when turned on, as the evening reminder does.
 */
@Composable
private fun UsualTimeRow(model: AppModel, on: Boolean) {
    val context = LocalContext.current
    var allowed by remember { mutableStateOf(Reminders.canNotify(context)) }
    LifecycleResumeEffect(Unit) {
        allowed = Reminders.canNotify(context)
        onPauseOrDispose { }
    }
    val ask = rememberNotificationPermission { allowed = Reminders.canNotify(context) }
    SwitchRow(stringResource(R.string.usual_time_nudge), stringResource(R.string.usual_time_detail), on,
        Modifier.padding(horizontal = Space.l, vertical = Space.s)) { v ->
        model.updatePreferences { it.copy(usualTimeNudge = v) }
        if (v && !allowed) ask()
    }
    if (on && !allowed) Text(stringResource(R.string.notifications_off), style = Theme.type.footnote, color = Theme.colors.destructive,
        modifier = Modifier.padding(horizontal = Space.l, vertical = Space.s))
}

/** What a mala may count as when the person types their own number. */
private const val MALA_MIN = 1
private const val MALA_MAX = 10_000

private const val DEFAULT_MALA = 108

/**
 * "A mala counts as": one number field (1–10,000). Only a number in range is
 * taken, so no hint is needed; emptied, it keeps the last value until retyped.
 * "Reset to n" shows while the value isn't the default it would return to:
 * 108 in General, the general size on a practice (whose reset clears its own).
 */
@Composable
private fun MalaField(value: Int, resetTo: Int?, reset: (() -> Unit)? = null, pick: (Int) -> Unit) {
    // Not keyed on [value]: each keystroke saves, and a save landing late must not undo the next one.
    var text by remember { mutableStateOf(value.toString()) }
    OutlinedTextField(
        text, { t ->
            val digits = t.filter { c -> c in '0'..'9' }.take(5)
            text = digits
            digits.toIntOrNull()?.takeIf { it in MALA_MIN..MALA_MAX }?.let(pick)
        },
        label = { Text(stringResource(R.string.mala_counts_as)) }, singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        modifier = Modifier.fillMaxWidth(),
    )
    if (resetTo != null) {
        TextButton(onClick = {
            text = resetTo.toString()
            reset?.invoke() ?: pick(resetTo)
        }) { Text(stringResource(R.string.mala_reset, resetTo.grouped())) }
    }
}

/** Settings › General › Language: the current choice; the page is [LanguageScreen]. */
@Composable
private fun LanguageRow(open: () -> Unit) {
    val current = AppCompatDelegate.getApplicationLocales().takeIf { !it.isEmpty }?.get(0)?.language
    ListRow(stringResource(R.string.language), detail = current?.let(::nativeName) ?: stringResource(R.string.system_default), chevron = true, onClick = open)
}

/** The language's own name as CLDR writes it, never capitalised: "polski", "čeština", "Deutsch". */
internal fun nativeName(code: String): String {
    val locale = ULocale.forLanguageTag(code)
    return LocaleDisplayNames.getInstance(locale, DisplayContext.CAPITALIZATION_NONE).languageDisplayName(locale.language)
}

/** Add any built-in practice the path allows, or a custom one, at any time. */
@Composable
private fun AddPracticeDialog(model: AppModel, close: () -> Unit) {
    val snapshot by model.snapshot.collectAsStateWithLifecycle()
    var custom by remember { mutableStateOf(false) }
    val tracked = snapshot.practices.map { it.id }.toSet()
    val prefs = snapshot.preferences
    val options = Catalogue.available(prefs.finishedNgondro, tracked).filter { it.id !in tracked }
    val add = { p: TrackedPractice ->
        model.addPractice(p)
        close()
    }
    if (custom) {
        CustomPracticeDialog(onDismiss = close) { p, streakOnly -> add(TrackedPractice(p, wantsStreakOnly = streakOnly)) }
        return
    }
    AlertDialog(
        onDismissRequest = close,
        title = { Text(stringResource(R.string.add_practice)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(Space.m)) {
                options.forEach { p ->
                    PracticeName(p, modifier = Modifier.fillMaxWidth().clickable { add(TrackedPractice(p, wantsStreakOnly = p.streakOnlyByDefault)) })
                }
                Row(Modifier.fillMaxWidth().clickable { custom = true }, verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.Add, contentDescription = null, tint = Theme.colors.accent)
                    Text(stringResource(R.string.your_own_practice), color = Theme.colors.accent, modifier = Modifier.padding(start = Space.s))
                }
            }
        },
        confirmButton = { TextButton(onClick = close) { Text(stringResource(R.string.cancel)) } },
    )
}

/** One practice's own settings: name (custom), streak-only, target, mala override, archive. */
@Composable
fun PracticeSettingsScreen(model: AppModel, practiceId: String, openCorrect: (String) -> Unit = {}, back: () -> Unit) {
    val snapshot by model.snapshot.collectAsStateWithLifecycle()
    val p = snapshot.practices.firstOrNull { it.id == practiceId } ?: return
    val save = { q: TrackedPractice -> model.save(q) }
    Page(p.practice.shownName(), back) {
        if (p.practice.isCustom) {
            DebouncedField(p.practice.name, stringResource(R.string.name), numeric = false) { v ->
                if (v.isNotBlank()) save(p.copy(practice = p.practice.copy(name = v.trim())))
            }
        } else {
            PracticeName(p.practice, modifier = Modifier.fillMaxWidth().card())
        }
        if (!p.streakOnly) CountSection(p, snapshot.sessions) { openCorrect(p.id) }
        model.accounts?.let { PublicStreakRow(it, p.id, p.id in snapshot.publicPractices) }
        if (p.practice.streakOnlyAllowed) {
            Column(Modifier.fillMaxWidth().card()) {
                SwitchRow(stringResource(R.string.streak_only_switch), stringResource(R.string.streak_only_kept), p.streakOnly) {
                    save(p.copy(wantsStreakOnly = it))
                }
            }
        }
        if (!p.streakOnly) {
            SectionTitle(stringResource(R.string.counting))
            Column(Modifier.fillMaxWidth().card(), verticalArrangement = Arrangement.spacedBy(Space.m)) {
                DebouncedField(p.practice.target?.toString().orEmpty(), stringResource(R.string.target_per_round), numeric = true) { v ->
                    save(p.copy(practice = p.practice.copy(target = v.filter { it in '0'..'9' }.take(9).toIntOrNull()?.takeIf { it > 0 })))
                }
                val default = snapshot.preferences.malaSize
                MalaField(p.practice.malaSize ?: default, resetTo = default.takeIf { p.practice.malaSize.let { it != null && it != default } },
                    reset = { save(p.copy(practice = p.practice.copy(malaSize = null))) }) { v ->
                    save(p.copy(practice = p.practice.copy(malaSize = v)))
                }
            }
        }
        Column(Modifier.fillMaxWidth().card(), verticalArrangement = Arrangement.spacedBy(Space.xs)) {
            TextButton(onClick = {
                save(p.copy(archived = !p.archived))
                if (!p.archived) back()
            }) { Text(stringResource(if (p.archived) R.string.unarchive else R.string.archive)) }
            Text(stringResource(R.string.archive_detail), style = MaterialTheme.typography.bodySmall, color = Theme.colors.muted)
        }
    }
}

/**
 * "Friends see this streak": private by default, and only the days practised
 * in the app are shared, never counts. Only for an account with keys here,
 * since a statement is signed by the account's identity.
 */
@Composable
private fun PublicStreakRow(accounts: app.duongondro.account.AccountManager, practiceId: String, isPublic: Boolean) {
    val state by accounts.state.collectAsStateWithLifecycle()
    if (state.status != app.duongondro.account.AccountStatus.READY) return
    val scope = rememberCoroutineScope()
    var failed by remember { mutableStateOf(false) }
    // The switch moves at once; the store follows when the server has answered.
    var shown by remember(isPublic) { mutableStateOf(isPublic) }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Space.s)) {
        Column(Modifier.fillMaxWidth().card()) {
            SwitchRow(stringResource(R.string.friends_see_streak), null, shown) { on ->
                shown = on
                failed = false
                scope.launch {
                    try {
                        accounts.setPublic(practiceId, on)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        failed = true
                        shown = !on
                    }
                }
            }
        }
        Text(stringResource(R.string.friends_see_streak_footer), style = Theme.type.footnote, color = Theme.colors.muted,
            modifier = Modifier.padding(horizontal = Space.l))
        if (failed) Text(stringResource(R.string.account_error), style = Theme.type.footnote, color = Theme.colors.destructive,
            modifier = Modifier.padding(horizontal = Space.l))
    }
}

/**
 * Typing stays in local state, so the cursor never jumps and a field can be
 * emptied to retype; the value is saved half a second after the last change,
 * one write instead of one per keystroke.
 */
@Composable
private fun DebouncedField(initial: String, label: String, numeric: Boolean, save: (String) -> Unit) {
    var text by rememberSaveable { mutableStateOf(initial) }
    LaunchedEffect(text) {
        if (text == initial) return@LaunchedEffect
        delay(500)
        save(text)
    }
    OutlinedTextField(
        text, { text = if (numeric) it.filter { c -> c in '0'..'9' }.take(9) else it },
        label = { Text(label) }, singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = if (numeric) KeyboardType.Number else KeyboardType.Text),
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
fun ArchivedScreen(model: AppModel, openPractice: (String) -> Unit, back: () -> Unit) {
    val snapshot by model.snapshot.collectAsStateWithLifecycle()
    Page(stringResource(R.string.archived), back) {
        CardSection {
            snapshot.practices.filter { it.archived }.forEachIndexed { i, p ->
                if (i > 0) RowDivider()
                PracticeRow(p, openPractice)
            }
        }
    }
}

private val shortRevision: String get() {
    val revision = BuildConfig.GIT_REVISION
    return (if (revision == "unknown") revision else revision.take(7)) + if (BuildConfig.GIT_DIRTY) "-dirty" else ""
}

private const val REPOSITORY = "https://github.com/Duongondro/duongondro-android"
private const val SERVER_REPOSITORY = "https://github.com/Duongondro/duongondro-api"

/**
 * What is running, so anyone can match the app to its source: version, the
 * short commit with -dirty on development builds. Tap opens the commit on
 * GitHub, a long press copies the full hash.
 */
@Composable
private fun AboutSection(accounts: app.duongondro.account.AccountManager?, openAbout: () -> Unit, openFeedback: () -> Unit) {
    val revision = BuildConfig.GIT_REVISION
    val account = accounts?.state?.collectAsStateWithLifecycle()?.value?.status
    val server = accounts?.serverVersion?.collectAsStateWithLifecycle()?.value
    LaunchedEffect(account) { accounts?.loadServerVersion() }
    CardSection(stringResource(R.string.section_about), stringResource(R.string.source_footer)) {
        ListRow(stringResource(R.string.version), detail = "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
        RowDivider()
        CommitRow(stringResource(R.string.source), shortRevision, revision.takeIf { it != "unknown" }?.let { "$REPOSITORY/commit/$it" }, revision, Theme.colors.accent)
        // The server's commit, linked like the app's (iOS's About): only with an account, since local mode asks no server.
        server?.let { s ->
            RowDivider()
            val short = s.short.ifEmpty { s.revision.take(7) } + if (s.modified) "-dirty" else ""
            CommitRow(stringResource(R.string.server), short,
                s.revision.takeIf { it.isNotEmpty() && it != "unknown" }?.let { "$SERVER_REPOSITORY/commit/$it" }, s.revision, Theme.colors.muted)
        }
        RowDivider()
        ListRow(stringResource(R.string.feedback), chevron = true, onClick = openFeedback)
        RowDivider()
        ListRow(stringResource(R.string.about_and_contributors), chevron = true, onClick = openAbout)
    }
}

/** A commit: tap opens it on GitHub (when known), a long press copies the full hash. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun CommitRow(title: String, short: String, url: String?, full: String, tint: androidx.compose.ui.graphics.Color) {
    val context = LocalContext.current
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    Row(
        Modifier.fillMaxWidth().heightIn(min = Size.minTap).combinedClickable(
            onClick = { url?.let { context.openUrl(Intent(Intent.ACTION_VIEW, it.toUri())) } },
            onLongClick = { scope.launch { clipboard.setClipEntry(ClipData.newPlainText("commit", full).toClipEntry()) } },
        ).padding(horizontal = Space.l),
        horizontalArrangement = Arrangement.spacedBy(Space.s), verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, Modifier.weight(1f).padding(vertical = Space.s), style = Theme.type.body, color = Theme.colors.ink)
        Text(short, style = Theme.type.mono, color = tint)
        if (url != null) Icon(painterResource(R.drawable.ic_open), contentDescription = null, tint = Theme.colors.muted, modifier = Modifier.size(Space.l))
    }
}

/** About and contributors: the name, what is running, the humans who made it. */
@Composable
fun AboutScreen(openLicences: () -> Unit, back: () -> Unit) {
    val context = LocalContext.current
    val names = remember {
        runCatching {
            val text = context.assets.open("contributors.json").bufferedReader().readText()
            kotlinx.serialization.json.Json.decodeFromString<List<String>>(text)
        }.getOrDefault(emptyList())
    }
    Column(Modifier.fillMaxSize().background(Theme.colors.ground)) {
        TopBar(stringResource(R.string.section_about), back)
        Column(
            Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = Space.xl),
            verticalArrangement = Arrangement.spacedBy(Space.l),
        ) {
            Column(Modifier.fillMaxWidth().padding(top = Space.xl), horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(Space.s - Space.xxs)) {
                Text(stringResource(R.string.app_name), style = Theme.type.pageTitle, color = Theme.colors.accent)
                Text(buildAnnotatedString {
                    append("${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) · ")
                    withStyle(SpanStyle(fontFamily = Theme.type.mono.fontFamily, color = Theme.colors.accent)) { append(shortRevision) }
                }, style = Theme.type.subtitle, color = Theme.colors.muted, textAlign = TextAlign.Center)
                Text(stringResource(R.string.about_tagline), style = Theme.type.secondary, color = Theme.colors.muted, textAlign = TextAlign.Center)
            }
            if (names.isNotEmpty()) {
                CardSection(stringResource(R.string.made_by), stringResource(R.string.contributors_footer)) {
                    names.forEachIndexed { i, name ->
                        if (i > 0) RowDivider()
                        ListRow(name)
                    }
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = Space.xl).padding(top = Space.m, bottom = Space.xl),
            horizontalArrangement = Arrangement.spacedBy(Space.m - Space.xxs)) {
            OutlinedAction(stringResource(R.string.source_code), Modifier.weight(1f), height = Size.aboutButton) {
                context.openUrl(Intent(Intent.ACTION_VIEW, REPOSITORY.toUri()))
            }
            OutlinedAction(stringResource(R.string.licences), Modifier.weight(1f), height = Size.aboutButton, onClick = openLicences)
        }
    }
}

@Composable
fun LicencesScreen(back: () -> Unit) {
    val context = LocalContext.current
    val entries = listOf(
        Triple("Duongöndro for Android", "BSD-3-Clause", "https://github.com/Duongondro/duongondro-android/blob/main/LICENSE"),
        Triple("AndroidX, Jetpack Compose, Material 3", "Apache-2.0", "https://www.apache.org/licenses/LICENSE-2.0"),
        Triple("Kotlin, kotlinx.serialization", "Apache-2.0", "https://www.apache.org/licenses/LICENSE-2.0"),
        Triple("Material Symbols", "Apache-2.0", "https://github.com/google/material-design-icons/blob/master/LICENSE"),
        Triple("IBM Plex Sans", "SIL Open Font License 1.1", "https://github.com/IBM/plex/blob/master/LICENSE.txt"),
    )
    Page(stringResource(R.string.licences), back) {
        CardSection {
            entries.forEachIndexed { i, (name, licence, url) ->
                if (i > 0) RowDivider()
                Column(Modifier.fillMaxWidth().clickable { context.openUrl(Intent(Intent.ACTION_VIEW, url.toUri())) }
                    .padding(horizontal = Space.l, vertical = Space.s)) {
                    Text(name, style = Theme.type.body, color = Theme.colors.ink)
                    Text(licence, style = Theme.type.footnote, color = Theme.colors.muted)
                }
            }
        }
    }
}


/** Opens a link; a phone with no browser shows nothing rather than crashing. */
internal fun android.content.Context.openUrl(intent: Intent) {
    runCatching { startActivity(intent) }
}
