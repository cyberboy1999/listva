package dev.listva

import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import android.util.AtomicFile
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.*
import java.security.SecureRandom
import java.text.DateFormat
import java.util.Date
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

private const val VAULT_MAGIC = 0x4c565831 // LVX1
private const val BLOCK = 256 * 1024
private const val MAX_HEADER = 4 * 1024 * 1024
private const val MAX_VAULT = 32L * 1024 * 1024 * 1024
private val random = SecureRandom()
private fun randomBytes(size: Int) = ByteArray(size).also(random::nextBytes)
private fun DataInputStream.bytes(size: Int) = ByteArray(size).also { readFully(it) }

@Serializable
internal data class VaultFile(val id: String, val name: String, val mime: String, val size: Long)

@Serializable
internal data class VaultNote(val title: String = "", val body: String = "", val files: List<VaultFile> = emptyList())

private fun derive(password: String, salt: ByteArray): SecretKeySpec {
    require(password.length in 10..1024)
    val chars = password.toCharArray()
    val spec = PBEKeySpec(chars, salt, 600000, 256)
    chars.fill('0')
    try {
        val raw = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        return SecretKeySpec(raw, "AES").also { raw.fill(0) }
    } finally { spec.clearPassword() }
}

// All internal files, including temporary files, are ciphertext. The directory
// contains one atomic encrypted manifest and independent authenticated streams.
internal class SealedEntry private constructor(
    val dir: File, private val salt: ByteArray, private val key: SecretKeySpec, val note: VaultNote
) {
    companion object {
        fun create(root: File, password: String): SealedEntry {
            val salt = randomBytes(16)
            val entry = SealedEntry(File(root, UUID.randomUUID().toString()), salt, derive(password, salt), VaultNote())
            check(entry.dir.mkdirs())
            return entry.persist(entry.note)
        }

        fun unlock(dir: File, password: String): SealedEntry {
            return DataInputStream(AtomicFile(File(dir, "index")).openRead()).use { input ->
                require(input.readInt() == VAULT_MAGIC)
                val salt = input.bytes(16)
                val entry = SealedEntry(dir, salt, derive(password, salt), VaultNote())
                val data = entry.read(input, "index", MAX_HEADER)
                require(input.read() == -1)
                val contents = Json.decodeFromString<VaultNote>(data.decodeToString())
                data.fill(0)
                contents.validate()
                SealedEntry(dir, salt, entry.key, contents)
            }
        }

        private fun VaultNote.validate() {
            require(files.size <= 1000 && files.distinctBy { it.id }.size == files.size)
            files.forEach {
                require(UUID.fromString(it.id).toString() == it.id && it.size in 0..MAX_VAULT)
            }
            require(files.sumOf { it.size } <= MAX_VAULT)
        }

        fun unpack(root: File, source: InputStream, password: String): SealedEntry {
            val stage = File(root, ".import-${UUID.randomUUID()}")
            check(stage.mkdirs())
            try {
                val input = DataInputStream(source)
                require(input.readInt() == VAULT_MAGIC)
                val size = input.readInt()
                require(size in 52..MAX_HEADER + 52)
                File(stage, "index").writeBytes(input.bytes(size))
                val entry = unlock(stage, password)
                require(entry.note.files.sumOf { it.size } + 16 * 1024 * 1024 < stage.usableSpace)
                for (file in entry.note.files) {
                    val length = input.readLong()
                    require(length == encryptedSize(file.size))
                    File(stage, file.id).outputStream().use { out ->
                        val buffer = ByteArray(BLOCK)
                        var left = length
                        while (left > 0) {
                            val n = input.read(buffer, 0, minOf(left, BLOCK.toLong()).toInt())
                            require(n > 0)
                            out.write(buffer, 0, n)
                            left -= n
                        }
                        out.fd.sync()
                    }
                    entry.extract(file, null)
                }
                require(input.read() == -1)
                val target = File(root, UUID.randomUUID().toString())
                check(stage.renameTo(target))
                return SealedEntry(target, entry.salt, entry.key, entry.note)
            } finally { if (stage.exists()) stage.deleteRecursively() }
        }

        // Every stream includes a final empty record, even for empty files.
        private fun encryptedSize(size: Long) = size + 32L * ((size + BLOCK - 1) / BLOCK + 1)
    }

    private fun cipher(mode: Int, nonce: ByteArray, label: String) = Cipher.getInstance("AES/GCM/NoPadding").apply {
        init(mode, key, GCMParameterSpec(128, nonce))
        updateAAD("LVX1/$label".encodeToByteArray())
    }

    private fun write(out: DataOutputStream, label: String, bytes: ByteArray, size: Int) {
        val nonce = randomBytes(12)
        val data = cipher(Cipher.ENCRYPT_MODE, nonce, label).doFinal(bytes, 0, size)
        out.write(nonce)
        out.writeInt(data.size)
        out.write(data)
    }

    private fun read(input: DataInputStream, label: String, limit: Int): ByteArray {
        val nonce = input.bytes(12)
        val size = input.readInt()
        require(size in 16..limit + 16)
        return cipher(Cipher.DECRYPT_MODE, nonce, label).doFinal(input.bytes(size))
    }

    fun persist(value: VaultNote): SealedEntry {
        value.validate()
        val data = Json.encodeToString(value).encodeToByteArray()
        require(data.size <= MAX_HEADER)
        val file = AtomicFile(File(dir, "index"))
        val stream = file.startWrite()
        try {
            val out = DataOutputStream(stream)
            out.writeInt(VAULT_MAGIC)
            out.write(salt)
            write(out, "index", data, data.size)
            file.finishWrite(stream)
        } catch (e: Exception) {
            file.failWrite(stream)
            throw e
        } finally { data.fill(0) }
        return SealedEntry(dir, salt, key, value)
    }

    fun attach(name: String, mime: String, input: InputStream): SealedEntry {
        val file = File(dir, UUID.randomUUID().toString())
        var size = 0L
        val buf = ByteArray(BLOCK)
        try {
            file.outputStream().use { stream ->
                val out = DataOutputStream(stream)
                var index = 0
                while (true) {
                    var n = 0
                    while (n < BLOCK) {
                        val count = input.read(buf, n, BLOCK - n)
                        if (count < 0) break
                        require(count > 0)
                        n += count
                    }
                    size += n
                    require(size <= MAX_VAULT)
                    write(out, "${file.name}/${index++}", buf, n)
                    if (n == 0) break
                }
                stream.fd.sync()
            }
            val item = VaultFile(file.name, name.take(255), mime.take(255), size)
            return persist(note.copy(files = note.files + item))
        } catch (e: Exception) {
            file.delete()
            throw e
        } finally { buf.fill(0) }
    }

    fun extract(item: VaultFile, output: OutputStream?) {
        require(item in note.files)
        DataInputStream(File(dir, item.id).inputStream()).use { source ->
            var left = item.size
            var index = 0
            while (true) {
                val bytes = read(source, "${item.id}/${index++}", BLOCK)
                require(bytes.size.toLong() == minOf(BLOCK.toLong(), left))
                if (bytes.isEmpty()) break
                output?.write(bytes)
                left -= bytes.size
                bytes.fill(0)
            }
            require(source.read() == -1)
        }
    }

    fun pack(output: OutputStream) {
        val out = DataOutputStream(output)
        out.writeInt(VAULT_MAGIC)
        val header = AtomicFile(File(dir, "index")).readFully()
        out.writeInt(header.size)
        out.write(header)
        for (file in note.files) {
            extract(file, null)
            val size = encryptedSize(file.size)
            out.writeLong(size)
            File(dir, file.id).inputStream().use { check(it.copyTo(out, BLOCK) == size) }
        }
        out.flush()
    }
}

private enum class VaultAction { New, Open, Import, Attach, Export, Plain }
private data class VaultRequest(val action: VaultAction, val dir: File? = null, val uri: Uri? = null, val fileId: String? = null)
private val vaultIO = CoroutineScope(SupervisorJob() + Dispatchers.IO)
private val vaultMutex = Mutex()

@Composable
fun VaultPanel() {
    var showing by remember { mutableStateOf(false) }
    OutlinedButton(onClick = { showing = true }) { Text(tr("Защищённые заметки", "Protected notes")) }
    if (showing) {
        Dialog(onDismissRequest = {}, properties = DialogProperties(
            usePlatformDefaultWidth = false, securePolicy = SecureFlagPolicy.SecureOn
        )) {
            // Editable contents and passwords must never be serialized into saved activity state.
            CompositionLocalProvider(LocalSaveableStateRegistry provides null) {
                Surface(Modifier.fillMaxSize()) { VaultScreen { showing = false } }
            }
        }
    }
}

@Composable
private fun VaultScreen(close: () -> Unit) {
    val context = LocalContext.current
    val resolver = context.contentResolver
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    val root = remember { File(context.noBackupFilesDir, "vault").apply { mkdirs() } }
    var entries by remember { mutableStateOf<List<File>>(emptyList()) }
    var entry by remember { mutableStateOf<SealedEntry?>(null) }
    var draft by remember { mutableStateOf(VaultNote()) }
    var request by remember { mutableStateOf<VaultRequest?>(null) }
    var pending by remember { mutableStateOf<VaultRequest?>(null) }
    var password by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    var generation by remember { mutableIntStateOf(0) }
    var preview by remember { mutableStateOf<VaultFile?>(null) }
    var plain by remember { mutableStateOf<VaultFile?>(null) }
    var deleting by remember { mutableStateOf(false) }

    fun reload() {
        scope.launch {
            entries = withContext(Dispatchers.IO) {
                root.listFiles().orEmpty().filter { it.isDirectory && !it.name.startsWith('.') && File(it,"index").isFile }
                    .sortedByDescending { File(it, "index").lastModified() }
            }
        }
    }
    LaunchedEffect(Unit) { reload() }

    fun clear() {
        generation++
        password = ""
        confirm = ""
        request = null
        draft = VaultNote()
        entry = null
        preview = null
        deleting = false
        plain = null
    }
    fun lock() {
        val current = entry
        val latest = draft
        clear()
        if (current != null && latest != current.note) {
            vaultIO.launch(start = CoroutineStart.UNDISPATCHED) {
                vaultMutex.withLock {
                    withContext(Dispatchers.IO) {
                        runCatching { current.persist(latest) }.onFailure { error = true }
                    }
                }
            }
        }
    }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) lock() }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer); lock() }
    }

    // Save edits after a pause. A lifecycle lock separately flushes the latest
    // snapshot even when leaving the composition cancels this coroutine.
    LaunchedEffect(entry, draft, busy) {
        val current = entry ?: return@LaunchedEffect
        val latest = draft
        if (busy || latest == current.note) return@LaunchedEffect
        delay(700)
        val ticket = generation
        try {
            val written = vaultMutex.withLock {
                withContext(Dispatchers.IO) { current.persist(latest) }
            }
            if (generation == ticket && latest == draft) {
                entry = written
                error = false
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            error = true
        }
    }

    fun authenticate(task: VaultRequest) {
        val ticket = generation
        val secret = password
        password = ""
        confirm = ""
        busy = true
        error = false
        scope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    vaultMutex.withLock {
                        when (task.action) {
                            VaultAction.New -> SealedEntry.create(root, secret)
                            VaultAction.Import -> requireNotNull(resolver.openInputStream(requireNotNull(task.uri))).use {
                                SealedEntry.unpack(root, it, secret)
                            }
                            else -> {
                                val current = SealedEntry.unlock(requireNotNull(task.dir), secret)
                                when (task.action) {
                                    VaultAction.Attach -> {
                                        val uri = requireNotNull(task.uri)
                                        val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                                            if (it.moveToFirst()) it.getString(0) else null
                                        } ?: "File"
                                        requireNotNull(resolver.openInputStream(uri)).use {
                                            current.attach(name, resolver.getType(uri) ?: "application/octet-stream", it)
                                        }
                                    }
                                    VaultAction.Export, VaultAction.Plain -> {
                                        val original = if (task.action == VaultAction.Plain)
                                            current.note.files.first { it.id == task.fileId } else null
                                        original?.let { current.extract(it, null) }
                                        requireNotNull(resolver.openOutputStream(requireNotNull(task.uri), "wt")).use {
                                            if (original == null) current.pack(it) else current.extract(original, it)
                                        }
                                        current
                                    }
                                    else -> current
                                }
                            }
                        }
                    }
                }
            }
            busy = false
            if (generation == ticket) {
                result.onSuccess {
                    entry = it
                    draft = it.note
                    request = null
                }.onFailure { error = true }
            }
            reload()
        }
    }

    fun picked(uri: Uri?) {
        val task = pending
        pending = null
        if (task != null && uri != null) request = task.copy(uri = uri)
    }
    val read = rememberLauncherForActivityResult(OpenDocument()) { picked(it) }
    val write = rememberLauncherForActivityResult(CreateDocument("application/octet-stream")) { picked(it) }

    fun save(after: () -> Unit) {
        val current = entry ?: return
        val latest = draft
        val ticket = generation
        busy = true
        error = false
        scope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) { vaultMutex.withLock { current.persist(latest) } }
            }
            busy = false
            if (generation == ticket) result.onSuccess {
                entry = it
                after()
            }.onFailure { error = true }
            reload()
        }
    }
    val current = entry
    val prompt = request
    Column(Modifier.fillMaxSize().systemBarsPadding().imePadding().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(tr("Сейф", "Vault"), style = MaterialTheme.typography.headlineMedium)
            TextButton(enabled = !busy, onClick = {
                when {
                    current != null -> save { clear() }
                    prompt != null -> { clear(); error = false }
                    else -> close()
                }
            }) { Text(if (current != null) tr("Сохранить", "Save") else tr("Закрыть", "Close")) }
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (error) Text(tr("Не удалось выполнить операцию. Проверьте пароль, файл и свободное место.",
            "Operation failed. Check the password, file and disk space."), color = MaterialTheme.colorScheme.error)
        when {
            prompt != null -> {
                val creating = prompt.action == VaultAction.New
                Text(if (creating) tr("Отдельный пароль от 10 символов. Восстановить его нельзя.",
                    "Use a separate password of at least 10 characters. It cannot be recovered.")
                    else tr("Введите пароль записи для продолжения", "Enter the note password to continue"))
                OutlinedTextField(password, { if (it.length <= 1024) password = it }, Modifier.fillMaxWidth(),
                    singleLine = true, enabled = !busy, visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    label = { Text(tr("Пароль", "Password")) })
                if (creating) OutlinedTextField(confirm, { confirm = it }, Modifier.fillMaxWidth(),
                    singleLine = true, enabled = !busy, visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    label = { Text(tr("Повторите пароль", "Repeat password")) })
                Button(enabled = !busy && password.length >= 10 && (!creating || password == confirm),
                    onClick = { authenticate(prompt) }) { Text(tr("Продолжить", "Continue")) }
            }
            current == null -> {
                Text(tr("У каждой записи свой пароль. Сейф не входит в общую копию. Сохраняйте записи отдельно в файлы .lsvx.",
                    "Each entry has its own password. General backups exclude this vault. Export each entry separately as .lsvx."))
                Button(enabled = !busy, onClick = { request = VaultRequest(VaultAction.New) }) { Text(tr("Создать запись", "New entry")) }
                OutlinedButton(enabled = !busy, onClick = {
                    pending = VaultRequest(VaultAction.Import)
                    read.launch(arrayOf("*/*"))
                }) { Text(tr("Импорт .lsvx", "Import .lsvx")) }
                for (dir in entries) {
                    val date = DateFormat.getDateTimeInstance().format(Date(File(dir, "index").lastModified()))
                    TextButton(enabled = !busy, onClick = { request = VaultRequest(VaultAction.Open, dir) }) {
                        Text("$date   ·   ${dir.name.take(6)}")
                    }
                }
            }
            else -> {
                OutlinedTextField(draft.title, { if (it.length <= 4096) draft = draft.copy(title = it) },
                    Modifier.fillMaxWidth(), enabled = !busy, label = { Text(tr("Заголовок", "Title")) })
                OutlinedTextField(draft.body, { if (it.length <= 500000) draft = draft.copy(body = it) },
                    Modifier.fillMaxWidth(), enabled = !busy, minLines = 5, label = { Text(tr("Текст", "Text")) })
                Text(tr("После выбора файла снова потребуется пароль.", "After choosing a file, enter the password again."),
                    style = MaterialTheme.typography.bodySmall)
                for (item in draft.files) {
                    Text(item.name, style = MaterialTheme.typography.titleSmall)
                    Row {
                        if (item.size <= 8 * 1024 * 1024 && (item.mime.startsWith("image/") ||
                            item.mime.startsWith("text/"))) {
                            TextButton(enabled = !busy, onClick = { preview = if (preview == item) null else item }) {
                                Text(tr("Просмотр", "Preview"))
                            }
                        }
                        TextButton(enabled = !busy, onClick = { plain = item }) { Text(tr("Выгрузить", "Export file")) }
                    }
                    if (preview == item) key(item.id) { VaultPreview(current, item) }
                    if (plain == item) {
                        Text(tr("В выбранной папке останется незашифрованный файл.",
                            "This will create an unencrypted file in the chosen folder."), color = MaterialTheme.colorScheme.error)
                        TextButton(enabled = !busy, onClick = {
                            save {
                                pending = VaultRequest(VaultAction.Plain, current.dir, fileId = item.id)
                                clear()
                                write.launch("Listva-file")
                            }
                        }) { Text(tr("Сохранить открыто", "Save unencrypted")) }
                    }
                }
                OutlinedButton(enabled = !busy, onClick = {
                    save {
                        pending = VaultRequest(VaultAction.Attach, current.dir)
                        clear()
                        read.launch(arrayOf("*/*"))
                    }
                }) { Text(tr("Прикрепить файл", "Attach file")) }
                OutlinedButton(enabled = !busy, onClick = {
                    save {
                        pending = VaultRequest(VaultAction.Export, current.dir)
                        clear()
                        write.launch("Listva-${current.dir.name.take(6)}.lsvx")
                    }
                }) { Text(tr("Зашифрованная копия", "Encrypted export")) }
                TextButton(enabled = !busy, onClick = { deleting = !deleting }) { Text(tr("Удалить запись", "Delete entry")) }
                if (deleting) {
                    Text(tr("Запись и вложения будут удалены безвозвратно.", "Entry and files will be permanently deleted."))
                    Button(enabled = !busy, onClick = {
                        busy = true
                        clear()
                        scope.launch {
                            error = !withContext(Dispatchers.IO) { vaultMutex.withLock { current.dir.deleteRecursively() } }
                            busy = false
                            reload()
                        }
                    }) { Text(tr("Удалить навсегда", "Delete forever")) }
                }
            }
        }
    }
}

@Composable
private fun VaultPreview(entry: SealedEntry, item: VaultFile) {
    var image by remember { mutableStateOf<android.graphics.Bitmap?>(null) }
    var text by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(item) {
        runCatching {
            withContext(Dispatchers.IO) {
                val out = ByteArrayOutputStream()
                entry.extract(item, out)
                val bytes = out.toByteArray()
                if (item.mime.startsWith("image/")) {
                    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
                    require(options.outWidth > 0 && options.outHeight > 0)
                    options.inJustDecodeBounds = false
                    while (maxOf(options.outWidth, options.outHeight) / options.inSampleSize.coerceAtLeast(1) > 1600)
                        options.inSampleSize = options.inSampleSize.coerceAtLeast(1) * 2
                    image = requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options))
                } else text = bytes.decodeToString(0, minOf(32000, bytes.size))
                bytes.fill(0)
            }
        }.onFailure { text = tr("Просмотр недоступен", "Preview unavailable") }
    }
    image?.let { Image(it.asImageBitmap(), item.name, Modifier.fillMaxWidth().heightIn(max = 360.dp)) }
    text?.let { Text(it) }
}

