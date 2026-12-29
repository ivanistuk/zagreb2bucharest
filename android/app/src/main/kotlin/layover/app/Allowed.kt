package layover.app

import android.Manifest
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlinx.coroutines.launch

/** Whether Android lets the app show messages. You can change that in its settings at any time. */
@Composable
fun messagesAllowed(): Boolean {
    val messages = LocalContext.current.let { remember(it) { Messages(it) } }
    var allowed by remember { mutableStateOf(messages.allowed) }
    LifecycleResumeEffect(messages) {
        allowed = messages.allowed
        onPauseOrDispose {}
    }
    return allowed
}

/** What a switch for messages does. If they aren't [allowed] yet, Android asks you first, and only then [onChange] turns them on. */
@Composable
fun messageSwitch(allowed: Boolean, notes: SnackbarHostState, onChange: (Boolean) -> Unit): (Boolean) -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // Goes on as soon as they're allowed, also after a visit to Android's settings.
    var wanted by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(wanted, allowed) {
        if (wanted && allowed) {
            wanted = false
            onChange(true)
        }
    }
    fun refused() {
        scope.launch {
            notes.currentSnackbarData?.dismiss()
            if (notes.showSnackbar("Android doesn't let this app show notifications.", "Settings", duration = SnackbarDuration.Long) == SnackbarResult.ActionPerformed) {
                context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
            }
        }
    }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { if (!it) refused() }
    return { on ->
        wanted = on && !allowed
        when {
            !wanted -> onChange(on)
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> ask.launch(Manifest.permission.POST_NOTIFICATIONS)
            else -> refused()
        }
    }
}
