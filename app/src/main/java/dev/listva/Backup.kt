package dev.listva

import android.app.job.*
import android.content.*
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.provider.DocumentsContract
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.format.Formatter
import android.util.Base64
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import java.io.*
import java.nio.ByteBuffer
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.DateFormat
import java.util.Date
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.crypto.*
import javax.crypto.spec.*

private const val MAGIC = 0x4C535631 // LSV1
private const val CHUNK = 256 * 1024
private const val MAX_JSON = 64 * 1024 * 1024
private const val MAX_TOTAL = 128L * 1024 * 1024 * 1024
private val digestName = Regex("[a-f0-9]{64}")
private val codec = Json { encodeDefaults = true }

@Serializable
internal data class Snapshot(
    val notes: List<Note>,
    val created: Long = System.currentTimeMillis(),
    val theme: Int? = null,
    val grid: Boolean? = null,
    val scale: Float? = null,
    val accent: Int? = null,
    val sort: Int? = null,
    val order: String? = null
)

// A new salt derives an independent key for each archive. The record counter
// binds order, including the mandatory authenticated final empty record.
private class Records(password: String, salt: ByteArray) {
    private var sequence = 0L
    private val key = if (password.isEmpty()) null else {
        val spec = PBEKeySpec(password.toCharArray(), salt, 600000, 256)
        try {
            SecretKeySpec(SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded, "AES")
        } finally { spec.clearPassword() }
    }

    private fun transform(data: ByteArray, mode: Int): ByteArray {
        val nonce = ByteBuffer.allocate(12).putInt(MAGIC).putLong(sequence++).array()
        if (key == null) {
            val size = if (mode == Cipher.ENCRYPT_MODE) data.size else data.size - 32
            val md = MessageDigest.getInstance("SHA-256")
            md.update(nonce)
            md.update(data, 0, size)
            val checksum = md.digest()
            if (mode == Cipher.ENCRYPT_MODE) return data + checksum
            require(MessageDigest.isEqual(checksum, data.copyOfRange(size, data.size)))
            return data.copyOf(size)
        }
        return Cipher.getInstance("AES/GCM/NoPadding").run {
            init(mode, key, GCMParameterSpec(128, nonce))
            doFinal(data)
        }
    }

    fun write(out: DataOutputStream, bytes: ByteArray) {
        require(bytes.size <= CHUNK)
        val encoded = transform(bytes, Cipher.ENCRYPT_MODE)
        out.writeInt(encoded.size)
        out.write(encoded)
    }

    fun read(input: DataInputStream): ByteArray {
        val overhead = if (key == null) 32 else 16
        val count = input.readInt()
        require(count in overhead..CHUNK + overhead)
        return transform(ByteArray(count).also { input.readFully(it) }, Cipher.DECRYPT_MODE)
    }
}

private fun references(notes: List<Note>): Map<String, Long> {
    require(notes.size <= 100000)
    val ids = HashSet<String>()
    val files = linkedMapOf<String, Long>()
    var total = 0L
    for (note in notes) {
        require(UUID.fromString(note.id).toString() == note.id && ids.add(note.id))
        require(note.status in 0..2 && note.repeatRule.length <= 256)
        require(note.due in 0L..253402300799999L)
        note.validateSize()
        val revisions = codec.decodeFromString<List<Note>>(note.history)
        require(revisions.size <= 15 && revisions.all { it.history == "[]" })
        for (version in revisions + note) {
            if (version.media.isBlank()) continue
            val attachmentIds = hashSetOf<String>()
            for (element in Json.parseToJsonElement(version.media).jsonArray) {
                val id = element.jsonObject.getValue("id").jsonPrimitive.content
                require(UUID.fromString(id).toString() == id && attachmentIds.add(id))
                require(element.jsonObject.getValue("name").jsonPrimitive.isString)
                require(element.jsonObject.getValue("type").jsonPrimitive.isString)
                val hash = element.jsonObject.getValue("hash").jsonPrimitive.content
                val size = element.jsonObject.getValue("size").jsonPrimitive.long
                require(digestName.matches(hash) && size in 0..MAX_TOTAL)
                if (hash in files) require(files[hash] == size)
                else {
                    total += size
                    require(total <= MAX_TOTAL && files.size < 100000)
                    files[hash] = size
                }
            }
        }
    }
    return files
}

private fun MessageDigest.hex() = digest().joinToString("") { "%02x".format(it) }

internal fun saveArchive(context: Context, uri: Uri, snapshot: Snapshot, password: String) {
    val refs = references(snapshot.notes)
    val json = codec.encodeToString(snapshot).encodeToByteArray()
    require(json.size <= MAX_JSON)
    val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
    val records = Records(password, salt)
    val stream = requireNotNull(context.contentResolver.openOutputStream(uri, "wt"))
    DataOutputStream(stream.buffered()).use { out ->
        out.writeInt(MAGIC)
        out.writeBoolean(password.isNotEmpty())
        out.write(salt)
        for (i in json.indices step CHUNK) records.write(out, json.copyOfRange(i, minOf(i + CHUNK, json.size)))
        records.write(out, byteArrayOf())
        val buf = ByteArray(CHUNK)
        for ((hash, size) in refs) {
            val file = File(context.filesDir, "media/$hash")
            require(file.length() == size)
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { source ->
                var left = size
                while (left > 0) {
                    if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
                    val n = source.read(buf, 0, minOf(left, CHUNK.toLong()).toInt())
                    require(n > 0)
                    digest.update(buf, 0, n)
                    records.write(out, if (n == CHUNK) buf else buf.copyOf(n))
                    left -= n
                }
            }
            require(digest.hex() == hash)
        }
        records.write(out, byteArrayOf())
    }
}

private fun saveBackup(context: Context, uri: Uri, snapshot: Snapshot, password: String) {
    saveArchive(context, uri, snapshot, password)
    context.getSharedPreferences("backups", 0).edit().putLong("date", snapshot.created)
        .putLong("bytes", streamSize(context, uri)).apply()
}

private fun streamSize(context: Context, uri: Uri) = runCatching {
    context.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: -1L
}.getOrDefault(-1L)

internal fun loadArchive(context: Context, uri: Uri, password: String, stage: File): Snapshot {
    val stream = requireNotNull(context.contentResolver.openInputStream(uri))
    return DataInputStream(stream.buffered()).use { input ->
        require(input.readInt() == MAGIC)
        require(input.readBoolean() == password.isNotEmpty())
        val records = Records(password, ByteArray(16).also { input.readFully(it) })
        val metadata = ByteArrayOutputStream()
        while (true) {
            val part = records.read(input)
            if (part.isEmpty()) break
            require(metadata.size() + part.size <= MAX_JSON)
            metadata.write(part)
        }
        val snapshot = codec.decodeFromString<Snapshot>(metadata.toString("UTF-8"))
        val refs = references(snapshot.notes)
        require(stage.usableSpace > refs.values.sum() + metadata.size() * 3L + 16 * 1024 * 1024)
        for ((hash, size) in refs) {
            val md = MessageDigest.getInstance("SHA-256")
            File(stage, hash).outputStream().use { dest ->
                var left = size
                while (left > 0) {
                    val bytes = records.read(input)
                    require(bytes.isNotEmpty() && bytes.size <= left)
                    dest.write(bytes)
                    md.update(bytes)
                    left -= bytes.size
                }
                dest.fd.sync()
            }
            require(md.hex() == hash)
        }
        require(records.read(input).isEmpty() && input.read() == -1)
        snapshot
    }
}

private val restoreMutex = Mutex()
private val restoreStageName =
    Regex("restore-[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")

internal suspend fun restore(context: Context, uri: Uri, password: String): Int = restoreMutex.withLock {
    // This process owns all restores. Any matching staging directory left here came from an interrupted run.
    context.filesDir.listFiles()?.forEach { oldStage ->
        if (restoreStageName.matches(oldStage.name) && oldStage.isDirectory &&
            !java.nio.file.Files.isSymbolicLink(oldStage.toPath())) {
            oldStage.deleteRecursively()
        }
    }
    val stage = File(context.filesDir, "restore-${UUID.randomUUID()}")
    check(stage.mkdir())
    try {
        val snapshot = loadArchive(context, uri, password, stage)
        val dao = db(context).dao()
        val known = dao.all().mapTo(hashSetOf()) { it.id }
        val fresh = snapshot.notes.filterNot { it.id in known }
        val folder = File(context.filesDir, "media").apply { mkdirs() }
        for (hash in references(fresh).keys) {
            retainMedia(hash)
            val target = File(folder, hash)
            if (target.exists()) {
                val digest = MessageDigest.getInstance("SHA-256")
                target.inputStream().use { source ->
                    val bytes = ByteArray(CHUNK)
                    while (true) {
                        val n = source.read(bytes)
                        if (n == -1) break
                        digest.update(bytes, 0, n)
                    }
                }
                require(digest.hex() == hash)
            } else check(File(stage, hash).renameTo(target))
        }
        if (fresh.isNotEmpty()) dao.insertAll(fresh)
        if (known.isEmpty()) {
            val prefs = context.getSharedPreferences("ui", 0).edit()
            snapshot.scale?.takeIf { it in 0.7f..1.6f }?.let { prefs.putFloat("scale", it) }
            snapshot.accent?.takeIf { it in 0..3 }?.let { prefs.putInt("accent", it) }
            snapshot.sort?.takeIf { it in 0..3 }?.let { prefs.putInt("sort", it) }
            snapshot.order?.takeIf { it.length <= 1048576 }?.let { prefs.putString("order", it) }
            snapshot.grid?.let { prefs.putBoolean("grid", it) }
            snapshot.theme?.takeIf { it in 0..3 }?.let { prefs.putInt("theme", it) }
            prefs.apply()
        }
        if (fresh.any { it.due > 0 }) restoreAlarms(context)
        fresh.size
    } finally {
        stage.deleteRecursively()
    }
}

private suspend fun snapshot(context: Context): Snapshot {
    val prefs = context.getSharedPreferences("ui", 0)
    return Snapshot(db(context).dao().all(), theme = prefs.getInt("theme", 0), grid = prefs.getBoolean("grid", true),
        scale = prefs.getFloat("scale", 1f), accent = prefs.getInt("accent", 0), sort = prefs.getInt("sort", 0), order = prefs.getString("order", ""))
}

private fun writePdf(output: OutputStream, notes: List<Note>) {
    val document = PdfDocument()
    try {
        var pageNumber = 0
        val paint = TextPaint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { textSize = 13f }
        for (note in notes) {
            val text = note.title + "\n\n" + note.body
            val layout = StaticLayout.Builder.obtain(text, 0, text.length, paint, 515)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL).setLineSpacing(3f, 1f).build()
            var line = 0
            while (line < layout.lineCount) {
                val top = layout.getLineTop(line)
                var end = line + 1
                while (end < layout.lineCount && layout.getLineBottom(end) - top <= 762) end++
                val page = document.startPage(PdfDocument.PageInfo.Builder(595, 842, ++pageNumber).create())
                try {
                    page.canvas.translate(40f, 40f - top)
                    page.canvas.clipRect(0, top, 515, layout.getLineBottom(end - 1))
                    layout.draw(page.canvas)
                } finally { document.finishPage(page) }
                line = end
            }
        }
        document.writeTo(output)
    } finally { document.close() }
}

private suspend fun importText(context: Context, uri: Uri): Int {
    val text = requireNotNull(context.contentResolver.openInputStream(uri)).bufferedReader().use { reader ->
        val buffer = CharArray(8192)
        buildString {
            while (true) {
                val n = reader.read(buffer)
                if (n < 0) break
                require(length + n <= 2000000)
                append(buffer, 0, n)
            }
        }.removePrefix("\uFEFF")
    }
    require(text.isNotBlank())
    val notes = if (text.trimStart().startsWith("{")) {
        val obj = runCatching { Json.parseToJsonElement(text).jsonObject }.getOrNull()
        when {
            obj?.containsKey("notes") == true -> codec.decodeFromString<Snapshot>(text).notes
            obj?.containsKey("textContent") == true -> listOf(Note(
                title = obj["title"]?.jsonPrimitive?.content.orEmpty(),
                body = obj.getValue("textContent").jsonPrimitive.content
            ))
            else -> listOf(Note(body = text))
        }
    } else listOf(Note(body = text))
    val known = db(context).dao().all()
    references(notes).forEach { (hash, size) ->
        val target = File(context.filesDir, "media/$hash")
        require(target.isFile && target.length() == size)
    }
    val ids = known.mapTo(hashSetOf()) { it.id }
    val fresh = notes.filterNot { note ->
        note.id in ids || known.any { it.title == note.title && it.body == note.body && it.media == note.media }
    }
    if (fresh.isNotEmpty()) db(context).dao().insertAll(fresh)
    if (fresh.any { it.due > 0 }) restoreAlarms(context)
    return fresh.size
}

private fun Context.report(message: String) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()

@Composable
fun ExportPanel(notes: List<Note>) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var menu by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var format by remember { mutableStateOf("") }
    val export = rememberLauncherForActivityResult(CreateDocument("application/octet-stream")) { uri ->
        if (uri != null && format.isNotBlank()) scope.launch {
            busy = true
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    if (format == "lsv") saveArchive(context, uri, Snapshot(notes), "")
                    else requireNotNull(context.contentResolver.openOutputStream(uri, "wt")).use { out ->
                        when (format) {
                            "pdf" -> writePdf(out, notes)
                            "json" -> out.write(codec.encodeToString(Snapshot(notes)).encodeToByteArray())
                            else -> out.bufferedWriter().use { writer ->
                                for (note in notes) {
                                    if (format == "md") writer.write("# ")
                                    writer.write(note.title + "\n\n" + note.body + "\n\n")
                                }
                            }
                        }
                    }
                }
            }
            busy = false
            context.report(if (result.isSuccess) tr("Экспорт завершён", "Export complete")
                else tr("Не удалось записать файл", "Could not write file"))
        }
    }
    Box {
        TextButton(onClick = { menu = true }, enabled = notes.isNotEmpty() && !busy) {
            Text(tr("Экспорт", "Export"))
        }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            Text(tr("Без шифрования", "Unencrypted"), Modifier.padding(12.dp), style = MaterialTheme.typography.labelMedium)
            for (ext in listOf("txt", "md", "pdf", "json", "lsv")) DropdownMenuItem(
                text = { Text(if (ext == "lsv") tr("Архив с вложениями", "Archive with attachments") else ext.uppercase()) },
                onClick = {
                    menu = false
                    format = ext
                    export.launch("Listva-${System.currentTimeMillis()}.$ext")
                }
            )
        }
    }
}

@Composable
fun BackupPanel() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember { context.getSharedPreferences("backups", 0) }
    var password by remember { mutableStateOf("") }
    // Never fall back to plaintext if Android recreates the activity during document selection.
    var pendingPassword by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var enabled by remember { mutableStateOf(prefs.contains("tree")) }
    var last by remember { mutableStateOf(prefs.getLong("date", 0L)) }
    val counts=listOf(3,5,10,20)
    var limit by remember { mutableIntStateOf(prefs.getInt("limit",5)) }
    fun perform(block: suspend () -> String) {
        if (busy) return
        busy = true
        scope.launch {
            val result = runCatching { withContext(Dispatchers.IO) { block() } }
            busy = false
            if (result.isSuccess) password = ""
            last = prefs.getLong("date", 0L)
            context.report(result.getOrNull() ?: tr("Проверьте пароль, файл, свободное место и доступ к папке",
                "Check the password, file, storage space and folder access"))
        }
    }
    val save = rememberLauncherForActivityResult(CreateDocument("application/octet-stream")) { uri ->
        val captured = pendingPassword
        pendingPassword = null
        if (uri != null && captured == null) context.report(tr("Повторите сохранение", "Please save again"))
        if (uri != null && captured != null) perform {
            saveBackup(context, uri, snapshot(context), captured)
            tr("Копия сохранена", "Backup saved")
        }
    }
    val load = rememberLauncherForActivityResult(OpenDocument()) { uri ->
        if (uri != null) perform {
            val count = restore(context, uri, password)
            tr("Добавлено заметок — $count", "Notes added — $count")
        }
    }
    val text = rememberLauncherForActivityResult(OpenDocument()) { uri ->
        if (uri != null) perform {
            val count = importText(context, uri)
            tr("Добавлено заметок — $count", "Notes added — $count")
        }
    }
    val folder = rememberLauncherForActivityResult(OpenDocumentTree()) { uri ->
        if (uri != null) perform {
            enableDaily(context, uri, password)
            withContext(Dispatchers.Main) { enabled = true }
            tr("Ежедневные копии включены", "Daily backups enabled")
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(tr("Локальная копия", "Local backup"), style = MaterialTheme.typography.titleMedium)
        Text(tr("Выберите папку вне приложения. При удалении «Листвы» её данные будут удалены.",
            "Choose a folder outside the app. Uninstalling Listva deletes its private data."),
            style = MaterialTheme.typography.bodyMedium)
        OutlinedTextField(password, { password = it }, Modifier.fillMaxWidth(), singleLine = true,
            enabled = !busy, visualTransformation = PasswordVisualTransformation(),
            label = { Text(tr("Пароль копии", "Backup password")) },
            supportingText = { Text(tr("От 8 символов. Пустое поле — без шифрования.",
                "At least 8 characters. Leave blank for no encryption.")) })
        Row {
            TextButton(enabled = !busy && (password.isEmpty() || password.length >= 8),
                onClick = { pendingPassword = password; save.launch("Listva-${System.currentTimeMillis()}.lsv") }) { Text(tr("Сохранить", "Save")) }
            TextButton(enabled = !busy, onClick = { load.launch(arrayOf("*/*")) }) { Text(tr("Восстановить", "Restore")) }
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (last > 0) {
            val size = prefs.getLong("bytes", -1)
            Text(DateFormat.getDateTimeInstance().format(Date(last)) +
                if (size >= 0) " · " + Formatter.formatFileSize(context, size) else "",
                style = MaterialTheme.typography.labelMedium)
        }
        Text(tr("Восстановление добавит отсутствующие записи. Существующие останутся без изменений.",
            "Restore adds missing entries and leaves existing entries unchanged."), style = MaterialTheme.typography.bodySmall)
        TextButton(enabled = !busy && (enabled || password.length >= 8), onClick = {
            if (enabled) {
                context.getSystemService(JobScheduler::class.java).cancel(BACKUP_JOB)
                prefs.edit().remove("tree").remove("secret").apply()
                enabled = false
            } else folder.launch(null)
        }) { Text(if (enabled) tr("Отключить автокопии", "Disable daily backups") else tr("Папка автокопий", "Choose daily backup folder")) }
        Text(tr("Число ежедневных копий с паролем","Encrypted daily backups to keep"),
            style = MaterialTheme.typography.bodySmall)
        Choices(counts.map { it.toString() },counts.indexOf(limit)) {
            limit=counts[it]
            prefs.edit().putInt("limit",limit).apply()
        }
        if (prefs.getBoolean("failed", false)) Text(tr("Последняя автокопия не создана", "Last daily backup failed"),
            color = MaterialTheme.colorScheme.error)
        TextButton(enabled = !busy, onClick = { text.launch(arrayOf("*/*")) }) { Text(tr("Импорт TXT, MD или JSON", "Import TXT, MD or JSON")) }
    }
}

private const val BACKUP_JOB = 18439
private const val KEY_ALIAS = "listva.daily.v1"

private fun key(): SecretKey {
    val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
    return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
        init(KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256).build())
        generateKey()
    }
}

private fun enableDaily(context: Context, tree: Uri, password: String) {
    require(password.length >= 8)
    val secret = Cipher.getInstance("AES/GCM/NoPadding").run {
        init(Cipher.ENCRYPT_MODE, key())
        Base64.encodeToString(iv + doFinal(password.encodeToByteArray()), Base64.NO_WRAP)
    }
    context.contentResolver.takePersistableUriPermission(tree,
        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
    val job = JobInfo.Builder(BACKUP_JOB, ComponentName(context, BackupJob::class.java))
        .setPersisted(true).setRequiresStorageNotLow(true).setPeriodic(TimeUnit.DAYS.toMillis(1)).build()
    check(context.getSystemService(JobScheduler::class.java).schedule(job) == JobScheduler.RESULT_SUCCESS)
    context.getSharedPreferences("backups", 0).edit().putString("tree", tree.toString())
        .putString("secret", secret).putBoolean("failed", false).apply()
}

class BackupJob : JobService() {
    private var task: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        task = CoroutineScope(Dispatchers.IO).launch {
            val prefs = getSharedPreferences("backups", 0)
            val result = runCatching {
                val tree = Uri.parse(requireNotNull(prefs.getString("tree", null)))
                val encoded = Base64.decode(requireNotNull(prefs.getString("secret", null)), Base64.NO_WRAP)
                val password = Cipher.getInstance("AES/GCM/NoPadding").run {
                    init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, encoded.copyOf(12)))
                    doFinal(encoded, 12, encoded.size - 12).decodeToString()
                }
                val data = snapshot(this@BackupJob)
                val dir = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
                val uri = requireNotNull(DocumentsContract.createDocument(contentResolver, dir,
                    "application/octet-stream", "Listva-${data.created}.lsv"))
                try {
                    runInterruptible { saveBackup(this@BackupJob, uri, data, password) }
                } catch (e: Exception) {
                    runCatching { DocumentsContract.deleteDocument(contentResolver, uri) }
                    throw e
                }
                // Rotate only documents created by this installation in this directory.
                val previous = prefs.getString("rotation", "").orEmpty().lines().filter { it.isNotBlank() }
                val keep = listOf(uri.toString()) + previous.filter { it != uri.toString() }
                val limit=prefs.getInt("limit",5).coerceIn(3,20)
                prefs.edit().putString("rotation", keep.take(limit).joinToString("\n")).apply()
                keep.drop(limit).forEach { old ->
                    val oldUri = Uri.parse(old)
                    if (oldUri.authority == tree.authority &&
                        DocumentsContract.getTreeDocumentId(oldUri) == DocumentsContract.getTreeDocumentId(tree)) {
                        runCatching { DocumentsContract.deleteDocument(contentResolver, oldUri) }
                    }
                }
            }
            if (isActive) {
                prefs.edit().putBoolean("failed", result.isFailure).apply()
                runCatching { notifyFailure(result.isFailure) }
                jobFinished(params, result.isFailure)
            }
        }
        return true
    }

    private fun notifyFailure(failed:Boolean){
        val manager=getSystemService(android.app.NotificationManager::class.java)?:return
        if(!failed){manager.cancel(BACKUP_JOB);return}
        if(checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)!=android.content.pm.PackageManager.PERMISSION_GRANTED)return
        manager.createNotificationChannel(android.app.NotificationChannel("copies",tr("Резервные копии","Backups"),
            android.app.NotificationManager.IMPORTANCE_DEFAULT))
        val launch=android.app.PendingIntent.getActivity(this,BACKUP_JOB,Intent(this,MainActivity::class.java),
            android.app.PendingIntent.FLAG_IMMUTABLE)
        manager.notify(BACKUP_JOB,android.app.Notification.Builder(this,"copies")
            .setSmallIcon(R.drawable.mark)
            .setVisibility(android.app.Notification.VISIBILITY_SECRET)
            .setContentTitle(tr("Автокопия не создана","Automatic backup failed"))
            .setContentText(tr("Проверьте свободное место и доступ к папке.","Check storage and folder access."))
            .setContentIntent(launch).setAutoCancel(true).build())
    }
    override fun onStopJob(params: JobParameters): Boolean {
        task?.cancel()
        return true
    }
}

