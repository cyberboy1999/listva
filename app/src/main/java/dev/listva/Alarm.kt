package dev.listva

import android.Manifest
import android.annotation.SuppressLint
import android.app.*
import android.app.job.JobScheduler
import android.content.*
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.room.withTransaction
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.*
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale

private const val CHANNEL = "reminders"
internal const val ACTION_WAKE = "dev.listva.action.WAKE"
private const val FLAGS = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
private const val TRACE_TAG = "ListvaScheduler"
private fun trace(message: () -> String) {
    if (BuildConfig.DEBUG) Log.i(TRACE_TAG, message())
}
private val alarmScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
private val serial = Mutex()
private fun Context.manager() = getSystemService(NotificationManager::class.java)!!
private fun Context.alarms() = getSystemService(AlarmManager::class.java)!!
private fun Context.requestExactAlarms() {
    val uri = Uri.fromParts("package", packageName, null)
    try {
        startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, uri))
    } catch (_: ActivityNotFoundException) {
        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, uri))
    }
}
private fun Context.channel(): NotificationChannel {
    val manager = manager()
    return manager.getNotificationChannel(CHANNEL) ?: NotificationChannel(CHANNEL,
        tr("Напоминания", "Reminders"), NotificationManager.IMPORTANCE_HIGH).apply {
        enableVibration(true)
        manager.createNotificationChannel(this)
    }
}

@SuppressLint("MissingPermission")
private fun Context.showReminder(note: Note?) {
    val id = note?.id ?: "test"
    val uri = Uri.Builder().scheme("listva").authority("alarm").appendPath(id).build()
    val launch = Intent(this, MainActivity::class.java).setData(uri)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
    if (note != null) launch.putExtra("id", id)
    val locked = getSharedPreferences("lock", Context.MODE_PRIVATE).contains("pin")
    val heading = when {
        note == null -> tr("Проверка уведомлений", "Test notification")
        !locked && note.title.isNotBlank() -> note.title.trim()
        else -> tr("Напоминание", "Reminder")
    }
    val builder = Notification.Builder(this, channel().id)
        .setContentTitle(if (note == null) tr("Проверка уведомлений", "Test notification") else heading)
        .setContentText(tr("Откройте приложение для просмотра", "Open the app for details"))
        .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
        .setCategory(Notification.CATEGORY_REMINDER)
        .setVisibility(Notification.VISIBILITY_SECRET)
        .setAutoCancel(true)
        .setOnlyAlertOnce(true)
        .setContentIntent(PendingIntent.getActivity(this, 0, launch, FLAGS))
    if (note != null && !locked) {
        fun action(label: String, verb: String) {
            val intent = Intent(this, AlarmReceiver::class.java)
                .setData(uri.buildUpon().appendPath(note.due.toString()).build()).setAction(verb)
            val pending = PendingIntent.getBroadcast(this, 0, intent, FLAGS)
            builder.addAction(Notification.Action.Builder(null, label, pending).setAuthenticationRequired(true).build())
        }
        action(tr("Готово", "Done"), "done")
        action(tr("+10 мин", "+10 min"), "10")
        action(tr("+1 ч", "+1 h"), "60")
    }
    manager().notify(id, 1, builder.build())
    trace { "publish kind=${if (note == null) "test" else "reminder"}" }
}

private suspend fun Context.updateOccurrence(id: String, due: Long, transform: (Note) -> Note): Note? {
    val room = db(this)
    return room.withTransaction {
        val note = room.dao().get(id) ?: return@withTransaction null
        if (note.due != due || note.done || note.status == 2) return@withTransaction null
        transform(note).also { room.dao().put(it) }
    }
}

private fun Note.complete(now: Long): Note {
    val next = Rule.parse(repeatRule).next(due, now)
    return if (next == 0L) copy(done = true) else copy(due = next)
}

private suspend fun Context.refresh(intent: Intent? = null, changed: Note? = null) = serial.withLock {
    // Cancel only reminder jobs from older installations; backup uses a separate job.
    getSystemService(JobScheduler::class.java).apply {
        cancel(18440)
        cancel(18441)
    }
    val delivered = getSharedPreferences("alarm_delivery", Context.MODE_PRIVATE)
    val manager = manager()
    val now = System.currentTimeMillis()
    val path = intent?.data?.pathSegments
    if (intent != null && path?.size == 2 && !getSharedPreferences("lock", Context.MODE_PRIVATE).contains("pin")) {
        val id = path.first()
        val due = path.last().toLongOrNull() ?: return@withLock
        val action = intent.action
        if (delivered.getLong(id, 0L) != due) return@withLock
        val updated = updateOccurrence(id, due) {
            when (action) {
                "done" -> it.complete(now)
                "10", "60" -> it.copy(due = now + action.toLong() * 60000L)
                else -> it
            }
        }
        if (updated != null) {
            manager.cancel(id, 1)
            delivered.edit { remove(id); remove("sent:$id") }
        }
    }
    if (changed != null && (changed.done || changed.status == 2 || changed.due != delivered.getLong(changed.id, 0))) {
        manager.cancel(changed.id, 1)
        delivered.edit { remove(changed.id); remove("sent:" + changed.id) }
    }
    val wake = PendingIntent.getBroadcast(this, 0,
        Intent(this, AlarmReceiver::class.java).setAction(ACTION_WAKE), FLAGS)
    val clock = alarms()
    if (!clock.canScheduleExactAlarms()) {
        clock.cancel(wake)
        trace { "paused exact=false" }
        return@withLock
    }
    val allowed = channel().importance != NotificationManager.IMPORTANCE_NONE && manager.areNotificationsEnabled()
    var earliest = Long.MAX_VALUE
    for (saved in db(this).dao().activeAlarms()) {
        var note = saved
        val rule = Rule.parse(note.repeatRule)
        if (note.due <= now && delivered.getLong(note.id, 0L) == note.due) {
            // Skip the missed window once after a long shutdown, even on a second resync.
            val notified = delivered.getLong("sent:" + note.id, note.due)
            val next = rule.next(note.due, notified)
            if (next == 0L) continue
            if (next > now) {
                earliest = minOf(earliest, next)
                continue
            }
            if (!allowed) continue
            note = updateOccurrence(note.id, note.due) { it.copy(due = next) } ?: continue
        }
        if (note.due > now) {
            earliest = minOf(earliest, note.due)
        } else if (allowed) {
            showReminder(note)
            delivered.edit { putLong(note.id, note.due); putLong("sent:" + note.id, now) }
            val next = rule.next(note.due, now)
            if (next > 0) earliest = minOf(earliest, next)
        }
    }
    if (earliest == Long.MAX_VALUE) {
        clock.cancel(wake)
    } else {
        try {
            clock.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, earliest, wake)
            trace { "scheduled exact=true due=$earliest" }
        } catch (_: SecurityException) {
            clock.cancel(wake)
            trace { "paused exact=false" }
        }
    }
}

fun restoreAlarms(context: Context) {
    val app = context.applicationContext
    alarmScope.launch { app.refresh() }
}

fun schedule(context: Context, note: Note) {
    val app = context.applicationContext
    alarmScope.launch { app.refresh(changed = note) }
}

class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        trace { "receiver action=${intent.action}" }
        when (intent.action) {
            ACTION_WAKE, Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED,
            AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED ->
                if (intent.data != null) return
            "done", "10", "60" -> {
                val uri = intent.data ?: return
                if (uri.scheme != "listva" || uri.authority != "alarm" ||
                    uri.pathSegments.size != 2 || uri.pathSegments.first().isBlank() ||
                    (uri.lastPathSegment?.toLongOrNull() ?: 0L) <= 0L) return
            }
            else -> return
        }
        val result = goAsync()
        alarmScope.launch {
            try { context.applicationContext.refresh(intent) }
            finally { result.finish() }
        }
    }
}

private fun Long.local() = Instant.ofEpochMilli(this).atZone(ZoneId.systemDefault())
private fun Long.caption() = local().format(DateTimeFormatter.ofPattern("d MMM yyyy · HH:mm"))
private fun Context.pickDate(date: LocalDate, accept: (LocalDate) -> Unit) {
    DatePickerDialog(this, { _, y, m, d -> accept(LocalDate.of(y, m + 1, d)) },
        date.year, date.monthValue - 1, date.dayOfMonth).show()
}

private fun Context.pickTime(due: Long, accept: (Long) -> Unit) {
    val start = due.local()
    pickDate(start.toLocalDate()) { date ->
        TimePickerDialog(this, { _, h, m ->
            accept(date.atTime(h, m).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli())
        }, start.hour, start.minute, android.text.format.DateFormat.is24HourFormat(this)).show()
    }
}

@Composable
private fun ChipLine(options: List<String>, selected: (Int) -> Boolean, choose: (Int) -> Unit) {
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        options.forEachIndexed { index, label ->
            FilterChip(selected(index), { choose(index) }, { Text(label) })
        }
    }
}

@Composable
fun AlarmPanel(note: Note, change: (Note) -> Unit) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var exact by remember { mutableStateOf(context.alarms().canScheduleExactAlarms()) }
    DisposableEffect(lifecycle, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) exact = context.alarms().canScheduleExactAlarms()
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    var diagnostics by remember { mutableStateOf(false) }
    val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        restoreAlarms(context)
    }
    val rule = Rule.parse(note.repeatRule)
    val now = System.currentTimeMillis()
    var expanded by remember(note.id) { mutableStateOf(false) }
    fun setRule(new: Rule) = change(note.copy(repeatRule = new.copy(
        anchor = new.anchor.takeIf { it > 0 } ?: note.due
    ).encode()))
    fun prompt() {
        if (!context.manager().areNotificationsEnabled()) notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    Column {
        TextButton(onClick = {
            if (note.due > 0) expanded = !expanded
            else context.pickTime(now + 3600000) { time ->
                change(note.copy(due = time, done = false, repeatRule = Rule(anchor = time).encode()))
                expanded = true
                prompt()
            }
        }) {
            Text(when {
                note.due == 0L -> tr("＋ Напоминание", "＋ Reminder")
                note.done -> "✓ " + note.due.caption()
                !exact -> note.due.caption()
                note.due < now -> tr("Просрочено · ", "Overdue · ") + note.due.caption()
                else -> note.due.caption()
            })
        }
        if (!exact && note.due > 0 && !note.done) {
            Text(tr("Напоминание приостановлено. Расписание сохранено.",
                "Reminder paused. Your schedule is saved."))
            TextButton(onClick = { context.requestExactAlarms() }) {
                Text(tr("Разрешить точные сигналы", "Allow exact alarms"))
            }
        }
        if (note.due != 0L && expanded) {
            Row(Modifier.horizontalScroll(rememberScrollState())) {
                TextButton(onClick = { context.pickTime(note.due) { time ->
                    change(note.copy(due = time, done = false, repeatRule = rule.copy(anchor = time).encode()))
                    prompt()
                } }) { Text(tr("Изменить", "Edit")) }
                TextButton(onClick = {
                    change(if (note.done) note.copy(done = false) else note.complete(System.currentTimeMillis()))
                }) { Text(if (note.done) tr("Вернуть", "Reopen") else tr("Готово", "Done")) }
                TextButton(onClick = { change(note.copy(due = 0L, repeatRule = "", done = false)) }) {
                    Text(tr("Убрать", "Remove"), color = MaterialTheme.colorScheme.error)
                }
            }
            Text(tr("Повтор", "Repeat"), style = MaterialTheme.typography.labelLarge)
            ChipLine(listOf(tr("Нет", "Never"), tr("День", "Day"), tr("Неделя", "Week"),
                tr("Месяц", "Month"), tr("Год", "Year"), tr("Дни недели", "Weekdays"),
                tr("Минуты", "Minutes")), { rule.type == it }) {
                setRule(rule.copy(type = it, step = if (it == 6) 30 else 1,
                    days = 1 shl (note.due.local().dayOfWeek.value - 1)))
            }
            if (rule.type == 5) {
                ChipLine(DayOfWeek.values().map { it.getDisplayName(TextStyle.SHORT, Locale.getDefault()) },
                    { rule.days and (1 shl it) != 0 }) {
                    val days = rule.days xor (1 shl it)
                    if (days != 0) setRule(rule.copy(days = days))
                }
            } else if (rule.type != 0) {
                var value by remember(note.id, rule.type) { mutableStateOf(rule.step.toString()) }
                OutlinedTextField(value, {
                    if (it.length <= 4 && it.all(Char::isDigit)) {
                        value = it
                        setRule(rule.copy(step = (it.toIntOrNull() ?: 1).coerceAtLeast(1)))
                    }
                }, label = { Text(tr("Интервал (по умолчанию 1)", "Interval (default 1)")) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true)
            }
            if (rule.type != 0) {
                Row {
                    TextButton(onClick = {
                        context.pickDate(if (rule.end > 0) LocalDate.ofEpochDay(rule.end) else note.due.local().toLocalDate()) {
                            setRule(rule.copy(end = maxOf(it.toEpochDay(), note.due.local().toLocalDate().toEpochDay())))
                        }
                    }) { Text(if (rule.end == 0L) tr("Дата окончания", "End date")
                        else tr("До ", "Until ") + LocalDate.ofEpochDay(rule.end)) }
                    if (rule.end != 0L) TextButton(onClick = { setRule(rule.copy(end = 0)) }) {
                        Text(tr("Бессрочно", "Forever"))
                    }
                }
            }
            Text(tr("Приоритет", "Priority"), style = MaterialTheme.typography.labelLarge)
            ChipLine(listOf(tr("Низкий", "Low"), tr("Обычный", "Normal"), tr("Высокий", "High")),
                { rule.priority == it }) { setRule(rule.copy(priority = it)) }
            Text(tr("Отложить от текущего времени", "Snooze from now"), style = MaterialTheme.typography.labelLarge)
            val delays = listOf(5, 10, 15, 30, 60)
            ChipLine(delays.map { "$it " + tr("мин", "min") } + tr("Другое", "Custom"), { false }) {
                if (it == delays.size) context.pickTime(now + 600000) { time ->
                    change(note.copy(due = time, done = false))
                } else change(note.copy(due = System.currentTimeMillis() + delays[it] * 60000L, done = false))
            }
            TextButton(onClick = { diagnostics = true }) { Text(tr("Диагностика", "Diagnostics")) }
        }
        if (note.due > 0 && !context.manager().areNotificationsEnabled()) {
            TextButton(onClick = { prompt() }) {
                Text(tr("Уведомления отключены", "Notifications disabled"), color = MaterialTheme.colorScheme.error)
            }
        }
    }
    if (diagnostics) Diagnostics { diagnostics = false }
}

@Composable
internal fun Diagnostics(close: () -> Unit) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var statusRevision by remember { mutableIntStateOf(0) }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) statusRevision++
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    val enabled = remember(statusRevision) { context.manager().areNotificationsEnabled() }
    val channelEnabled = remember(statusRevision) { context.channel().importance > 0 }
    val exact = remember(statusRevision) { context.alarms().canScheduleExactAlarms() }
    val battery = context.getSystemService(PowerManager::class.java)!!
    val background = remember(statusRevision) { context.getSystemService(ActivityManager::class.java)!!.isBackgroundRestricted }
    val optimized = remember(statusRevision) { !battery.isIgnoringBatteryOptimizations(context.packageName) }
    val powerSaving = remember(statusRevision) { battery.isPowerSaveMode }
    var next by remember { mutableStateOf<Long?>(null) }
    LaunchedEffect(Unit) {
        next = db(context).dao().activeAlarms().firstOrNull { it.due > System.currentTimeMillis() }?.due
    }
    fun yn(b: Boolean) = if (b) tr("да", "yes") else tr("нет", "no")
    val uri = Uri.fromParts("package", context.packageName, null)
    fun settings(intent: Intent) {
        try {
            context.startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, uri))
        }
    }
    AlertDialog(onDismissRequest = close, title = { Text(tr("Диагностика", "Diagnostics")) },
        confirmButton = { TextButton(onClick = close) { Text(tr("Закрыть", "Close")) } },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(tr("Ближайшее", "Upcoming") + " · " + (next?.caption() ?: "—"))
                TextButton(onClick = { settings(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)) }) {
                    Text(tr("Уведомления", "Notifications") + " · " + yn(enabled))
                }
                TextButton(onClick = { settings(Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                    .putExtra(Settings.EXTRA_CHANNEL_ID, CHANNEL)) }) {
                    Text(tr("Канал, звук и вибрация", "Channel, sound & vibration") + " · " + yn(channelEnabled))
                }
                TextButton(onClick = { context.requestExactAlarms() }) {
                    Text(tr("Точные сигналы", "Exact alarms") + " · " + yn(exact))
                }
                Text(tr("Ограничен фон", "Background restricted") + " · " + yn(background))
                Text(tr("Оптимизация батареи", "Battery optimization") + " · " + yn(optimized))
                Text(tr("Энергосбережение", "Power saving") + " · " + yn(powerSaving))
                TextButton(onClick = { settings(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, uri)) }) {
                    Text(tr("Настройки приложения", "App settings"))
                }
                Text(tr("Без доступа к точным сигналам напоминания приостановлены, расписание сохраняется. После принудительной остановки снова откройте приложение.",
                    "Without exact alarm access, reminders are paused and schedules are kept. Reopen after a force stop."))
                Button(onClick = { context.showReminder(null) }, enabled = enabled && channelEnabled) {
                    Text(tr("Тест уведомлений", "Test notifications"))
                }
            }
        })
}

@Composable
fun CalendarPanel(notes: List<Note>, open: (Note) -> Unit) {
    val context = LocalContext.current
    var date by remember { mutableStateOf(LocalDate.now()) }
    var mode by remember { mutableIntStateOf(2) }
    var filter by remember { mutableIntStateOf(0) }
    var diagnostics by remember { mutableStateOf(false) }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) { delay(30000); now = System.currentTimeMillis() }
    }
    val first = when (mode) {
        0 -> date
        1 -> date.with(DayOfWeek.MONDAY)
        else -> date.withDayOfMonth(1)
    }
    val end = when (mode) {
        0 -> first.plusDays(1)
        1 -> first.plusWeeks(1)
        else -> first.plusMonths(1)
    }
    fun move(step: Long) {
        date = when (mode) {
            0 -> date.plusDays(step)
            1 -> date.plusWeeks(step)
            else -> date.plusMonths(step)
        }
    }
    val reminders = remember(notes) { notes.filter { it.status != 2 && it.due > 0 }.sortedBy { it.due } }
    val counts = remember(reminders) { reminders.groupingBy { it.due.local().toLocalDate() }.eachCount() }
    val visible = remember(reminders, filter, now, first, end) {
        reminders.filter {
            when (filter) {
                1 -> !it.done && it.due >= now
                2 -> !it.done && it.due < now
                3 -> it.done
                else -> it.due.local().toLocalDate().let { day -> day >= first && day < end }
            }
        }
    }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        item {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween) {
                TextButton(onClick = { date = LocalDate.now(); filter = 0 }) { Text(tr("Сегодня", "Today")) }
                TextButton(onClick = { diagnostics = true }) { Text(tr("Диагностика", "Diagnostics")) }
                FilledTonalButton(modifier = Modifier.semantics {
                    contentDescription = tr("Создать напоминание", "Create reminder")
                }, onClick = {
                    val start = maxOf(date.atTime(9,0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli(),
                        System.currentTimeMillis() + 3600000)
                    context.pickTime(start) { open(Note(due = it, repeatRule = Rule(anchor = it).encode())) }
                }) { Text("＋") }
            }
            ChipLine(listOf(tr("День", "Day"), tr("Неделя", "Week"), tr("Месяц", "Month")),
                { mode == it }) { mode = it; filter = 0 }
            if (filter == 0) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { move(-1) }, modifier = Modifier.semantics {
                        contentDescription = tr("Предыдущий период", "Previous period")
                    }) { Text("‹", style = MaterialTheme.typography.headlineMedium) }
                    TextButton(onClick = { context.pickDate(date) { date = it } }) {
                        Text(date.format(DateTimeFormatter.ofPattern(if (mode == 2) "LLLL yyyy" else "d MMM yyyy")),
                            style = MaterialTheme.typography.titleMedium)
                    }
                    TextButton(onClick = { move(1) }, modifier = Modifier.semantics {
                        contentDescription = tr("Следующий период", "Next period")
                    }) { Text("›", style = MaterialTheme.typography.headlineMedium) }
                }
                if (mode != 0) {
                    Row {
                        DayOfWeek.values().forEach {
                            Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                                Text(it.getDisplayName(TextStyle.SHORT, Locale.getDefault()),
                                    style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                    val start = first.with(DayOfWeek.MONDAY)
                    val rows = ((end.toEpochDay() - start.toEpochDay() + 6) / 7).toInt()
                    repeat(rows) { week ->
                        Row {
                            repeat(7) { index ->
                                val day = start.plusDays(week * 7L + index)
                                val selected = day == date
                                Surface(onClick = { date = day; mode = 0 }, modifier = Modifier.weight(1f),
                                    shape = CircleShape,
                                    color = if (selected) MaterialTheme.colorScheme.primary else androidx.compose.ui.graphics.Color.Transparent) {
                                    Column(Modifier.heightIn(min = 48.dp), horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.Center) {
                                        Text(day.dayOfMonth.toString(), style = MaterialTheme.typography.bodyMedium,
                                            color = if (day < first || day >= end) MaterialTheme.colorScheme.outline
                                                else LocalContentColor.current)
                                        counts[day]?.let { Text("• $it", style = MaterialTheme.typography.labelSmall) }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            ChipLine(listOf(tr("За период", "Period"), tr("Ближайшие", "Upcoming"),
                tr("Просрочено", "Overdue"), tr("Готово", "Done")), { filter == it }) { filter = it }
        }
        if (visible.isEmpty()) item {
            Text(tr("Нет напоминаний", "No reminders"), Modifier.padding(vertical = 24.dp))
        }
        items(visible, key = { it.id }) { note ->
            Card(onClick = { open(note) }, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp)) {
                    Text(note.title.ifBlank { tr("Напоминание", "Reminder") }, maxLines = 2,
                        style = MaterialTheme.typography.titleMedium)
                    Text((if (note.done) "✓ " else "") + note.due.caption(),
                        color = if (!note.done && note.due < now) MaterialTheme.colorScheme.error
                            else MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
    if (diagnostics) Diagnostics { diagnostics = false }
}
