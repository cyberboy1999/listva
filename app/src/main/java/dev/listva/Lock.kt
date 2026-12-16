package dev.listva

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.CancellationSignal
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey

private const val KEY_ALIAS = "listva.pin.v1"
private const val BIO = BiometricManager.Authenticators.BIOMETRIC_STRONG
private fun Context.lockPrefs() = getSharedPreferences("lock", Context.MODE_PRIVATE)
private tailrec fun Context.activity(): ComponentActivity = when (this) {
    is ComponentActivity -> this
    is ContextWrapper -> baseContext.activity()
    else -> error("LockGate requires an activity")
}
private fun Context.biometricStatus() = getSystemService(BiometricManager::class.java)
    ?.canAuthenticate(BIO) ?: BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE

private fun Context.canUseBio() = biometricStatus() == BiometricManager.BIOMETRIC_SUCCESS

private fun pinTag(digits: String, salt: ByteArray, create: Boolean): ByteArray {
    val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    val key = store.getKey(KEY_ALIAS, null) as? SecretKey ?: run {
        check(create)
        val algorithm = KeyProperties.KEY_ALGORITHM_HMAC_SHA256
        KeyGenerator.getInstance(algorithm, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_SIGN)
                .setDigests(KeyProperties.DIGEST_SHA256).build())
            generateKey()
        }
    }
    return Mac.getInstance("HmacSHA256").run {
        init(key)
        update(salt)
        doFinal(digits.toByteArray())
    }
}

private fun createPin(digits: String): String {
    val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
    return Base64.encodeToString(salt + pinTag(digits, salt, true), Base64.NO_WRAP)
}

private fun verifyPin(prefs: SharedPreferences, digits: String): Boolean {
    val raw = Base64.decode(prefs.getString("pin", ""), Base64.NO_WRAP)
    check(raw.size == 48)
    val ok = MessageDigest.isEqual(raw.copyOfRange(16, 48), pinTag(digits, raw.copyOf(16), false))
    val failures = if (ok) 0 else prefs.getInt("fails", 0) + 1
    val timeout = if (failures < 5) 0 else System.currentTimeMillis() + 30000L
    check(prefs.edit().putInt("fails", failures).putLong("until", timeout).commit())
    return ok
}

@Composable
fun LockGate(content: @Composable () -> Unit) {
    val activity = LocalContext.current.activity()
    val prefs = remember { activity.lockPrefs() }
    var enabled by remember { mutableStateOf(prefs.contains("pin")) }
    var locked by remember { mutableStateOf(enabled) }
    var started by remember { mutableStateOf(!enabled) }
    DisposableEffect(activity) {
        fun secure() {
            if (enabled) activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            else activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        secure()
        val updates = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == "pin" || key == null) {
                enabled = prefs.contains("pin")
                if (!enabled) locked = false
                secure()
            }
        }
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP && enabled) locked = true
        }
        activity.lifecycle.addObserver(observer)
        prefs.registerOnSharedPreferenceChangeListener(updates)
        onDispose {
            prefs.unregisterOnSharedPreferenceChangeListener(updates)
            activity.lifecycle.removeObserver(observer)
        }
    }
    // Preserve pending picker callbacks when the activity is stopped by an external picker.
    if (started) content()
    if (locked) {
        Dialog(onDismissRequest = { activity.moveTaskToBack(true) },
            properties = DialogProperties(dismissOnClickOutside = false,
                usePlatformDefaultWidth = false, securePolicy = SecureFlagPolicy.SecureOn)) {
            Surface(Modifier.fillMaxSize()) {
                Column(Modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState()).padding(26.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(14.dp, Alignment.CenterVertically)) {
                    Text(tr("Листва", "Listva"), style = MaterialTheme.typography.headlineLarge)
                    PinForm(activity, PinAction.Unlock) {
                        started = true
                        locked = false
                    }
                }
            }
        }
    }
}

private enum class PinAction { Enable, Unlock, Disable }

@Composable
private fun PinField(label: String, value: String, change: (String) -> Unit) {
    OutlinedTextField(value, { next ->
        if (next.length <= 12 && next.all { it in '0'..'9' }) change(next)
    }, singleLine = true, label = { Text(label) }, visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword))
}

@Composable
private fun PinForm(activity: ComponentActivity, action: PinAction, success: () -> Unit) {
    val prefs = remember { activity.lockPrefs() }
    val setup = action == PinAction.Enable
    var digits by remember { mutableStateOf("") }
    var repeat by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var until by remember { mutableLongStateOf(prefs.getLong("until", 0)) }
    var remaining by remember { mutableLongStateOf(0) }
    LaunchedEffect(until) {
        do {
            remaining = ((until - System.currentTimeMillis() + 999) / 1000).coerceIn(0, 30)
            if (remaining > 0) delay(1000)
        } while (remaining > 0)
    }
    val scope = rememberCoroutineScope()
    PinField(if (setup) tr("Новый PIN (6–12 цифр)", "New PIN (6–12 digits)") else "PIN", digits) { digits = it }
    if (setup) {
        PinField(tr("Повторите PIN", "Confirm PIN"), repeat) { repeat = it }
        Text(tr("PIN блокирует интерфейс. Забытый PIN нельзя восстановить.",
            "The PIN locks the interface. A forgotten PIN cannot be recovered."))
    }
    if (remaining > 0) Text(tr("Повторите через ", "Retry in ") + remaining + tr(" с", " s"))
    else if (message.isNotBlank()) Text(message,
        Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = MaterialTheme.colorScheme.error)
    Button(enabled = !busy && digits.length >= 6 && remaining == 0L && (!setup || digits == repeat),
        onClick = {
            val value = digits
            busy = true
            scope.launch {
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        if (setup) {
                            check(prefs.edit().putString("pin", createPin(value)).commit())
                            true
                        } else {
                            check(prefs.getLong("until", 0) <= System.currentTimeMillis())
                            val ok = verifyPin(prefs, value)
                            if (ok && action == PinAction.Disable) check(prefs.edit().clear().commit())
                            ok
                        }
                    }
                }
                busy = false
                digits = ""
                until = prefs.getLong("until", 0)
                if (result.getOrNull() == true) {
                    if (action != PinAction.Unlock) refreshWidgets(activity)
                    if (activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) success()
                } else message = if (result.isFailure) tr("Ошибка защищённого хранилища", "Secure storage error")
                    else tr("Неверный PIN", "Incorrect PIN")
            }
        }) {
        Text(when (action) {
            PinAction.Enable -> tr("Включить", "Enable")
            PinAction.Unlock -> tr("Открыть", "Unlock")
            PinAction.Disable -> tr("Отключить", "Disable")
        })
    }
    if (action == PinAction.Unlock && prefs.getBoolean("bio", false) && activity.canUseBio()) {
        val signal = remember { CancellationSignal() }
        DisposableEffect(Unit) { onDispose { signal.cancel() } }
        TextButton(onClick = {
            BiometricPrompt.Builder(activity).setTitle(tr("Открыть Листву", "Unlock Listva"))
                .setAllowedAuthenticators(BIO)
                .setNegativeButton("PIN", activity.mainExecutor) { _, _ -> }.build()
                .authenticate(signal, activity.mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                        if (!signal.isCanceled && activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) success()
                    }
                })
        }) { Text(tr("Биометрия", "Biometrics")) }
    }
}

@Composable
fun LockSettings() {
    val activity = LocalContext.current.activity()
    val prefs = activity.lockPrefs()
    var enabled by remember { mutableStateOf(prefs.contains("pin")) }
    var biometric by remember { mutableStateOf(prefs.getBoolean("bio", false)) }
    var status by remember { mutableIntStateOf(activity.biometricStatus()) }
    DisposableEffect(activity) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) status = activity.biometricStatus()
        }
        activity.lifecycle.addObserver(observer)
        onDispose { activity.lifecycle.removeObserver(observer) }
    }
    var show by remember { mutableStateOf(false) }
    Column {
        TextButton(onClick = { show = true }) {
            Text(if (enabled) tr("Отключить PIN", "Disable PIN") else tr("Настроить PIN", "Set PIN"))
        }
        if (enabled) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                val label = tr("Биометрия", "Biometrics")
                Text(label, Modifier.padding(end = 12.dp).clearAndSetSemantics {})
                Switch(biometric, {
                    biometric = it
                    prefs.edit().putBoolean("bio", it).apply()
                }, Modifier.semantics { contentDescription = label },
                    enabled = status == BiometricManager.BIOMETRIC_SUCCESS)
            }
            when (status) {
                BiometricManager.BIOMETRIC_SUCCESS -> Unit
                BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED -> {
                    Text(tr("Сначала добавьте отпечаток пальца в настройках Android.",
                        "Add a fingerprint in Android settings first."))
                    TextButton(onClick = {
                        val intent = android.content.Intent(android.provider.Settings.ACTION_BIOMETRIC_ENROLL)
                            .putExtra(android.provider.Settings.EXTRA_BIOMETRIC_AUTHENTICATORS_ALLOWED, BIO)
                        try {
                            activity.startActivity(intent)
                        } catch (_: android.content.ActivityNotFoundException) {
                            activity.startActivity(android.content.Intent(android.provider.Settings.ACTION_SECURITY_SETTINGS))
                        }
                    }) { Text(tr("Настроить отпечаток", "Set up fingerprint")) }
                }
                BiometricManager.BIOMETRIC_ERROR_HW_UNAVAILABLE ->
                    Text(tr("Датчик временно недоступен. Попробуйте позже.", "The sensor is temporarily unavailable. Try again later."))
                else -> Text(tr("Android пока не предоставляет подходящую биометрию. Доступен PIN.",
                    "Android does not currently offer a compatible biometric. Use your PIN."))
            }
        } else {
            Text(tr("Для разблокировки по биометрии сначала настройте PIN Листвы.",
                "Set a Listva PIN before enabling biometric unlock."))
        }
    }
    if (show) AlertDialog(onDismissRequest = { show = false },
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text(tr("Блокировка при выходе", "Lock on leaving")) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                PinForm(activity, if (enabled) PinAction.Disable else PinAction.Enable) {
                    enabled = prefs.contains("pin")
                    biometric = prefs.getBoolean("bio", false)
                    show = false
                }
            }
        }, confirmButton = { TextButton(onClick = { show = false }) { Text(tr("Отмена", "Cancel")) } })
}
