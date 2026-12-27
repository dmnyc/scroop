package com.scroop.app.ui.component

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.view.WindowManager
import android.widget.Toast
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.scroop.app.R

/** Building blocks shared by every surface that shows, copies, or exports a private key. */

private const val KEY_CLIPBOARD_CLEAR_MS = 60_000L

/** Dialogs live in their own window, so each one showing key material opts out of screenshots itself. */
internal val SecureDialogProperties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn)

private fun Context.findFragmentActivity(): FragmentActivity? {
    var ctx = this
    while (ctx is ContextWrapper) {
        if (ctx is FragmentActivity) return ctx
        ctx = ctx.baseContext
    }
    return null
}

/** Keeps the screen out of screenshots, recordings, and the app switcher while [enabled]. */
@Composable
internal fun SecureScreenEffect(enabled: Boolean) {
    val context = LocalContext.current
    DisposableEffect(enabled) {
        val window = if (enabled) context.findFragmentActivity()?.window else null
        val flag = WindowManager.LayoutParams.FLAG_SECURE
        val alreadySecure = window != null && window.attributes.flags and flag != 0
        if (!alreadySecure) window?.addFlags(flag)
        onDispose { if (!alreadySecure) window?.clearFlags(flag) }
    }
}

/** Copies key material flagged as sensitive, then clears it from the clipboard after a minute. */
internal fun copyKeyToClipboard(context: Context, key: String, toastMessage: String) {
    val clip = ClipData.newPlainText("", key)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        clip.description.extras = PersistableBundle().apply {
            putBoolean("android.content.extra.IS_SENSITIVE", true)
        }
    }
    val cm = context.getSystemService(ClipboardManager::class.java)
    cm.setPrimaryClip(clip)
    Toast.makeText(context, toastMessage, Toast.LENGTH_SHORT).show()
    // Auto-clear so the key doesn't sit on the clipboard indefinitely. Only clears if the
    // clipboard still holds this key, leaving any newer copy alone. On Android 10+ clipboard
    // access requires focus, so if the app is in the background at that point the clear is
    // skipped.
    Handler(Looper.getMainLooper()).postDelayed({
        val current = try {
            cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()
        } catch (_: SecurityException) {
            null
        }
        if (current == key) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                cm.clearPrimaryClip()
            } else {
                cm.setPrimaryClip(ClipData.newPlainText("", ""))
            }
        }
    }, KEY_CLIPBOARD_CLEAR_MS)
}

/**
 * Biometrics or the device PIN, pattern, or password. The credential on its own can't be asked for
 * before Android 11, where checking for it always reports "unsupported".
 */
private const val KEY_ACCESS_AUTHENTICATORS =
    BiometricManager.Authenticators.BIOMETRIC_WEAK or BiometricManager.Authenticators.DEVICE_CREDENTIAL

/**
 * Whether [canAuthenticate], a [BiometricManager] result, means the device has no lock to check
 * against. Any other failure must not be taken as permission to show a key.
 */
internal fun hasNoDeviceLock(canAuthenticate: Int): Boolean =
    canAuthenticate == BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED ||
        canAuthenticate == BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE

/**
 * Runs [onAuthenticated] once the user unlocks with biometrics or the device credential. Without a
 * device lock there is nothing to check against, so the action runs directly. If the check can't
 * be made for any other reason, the prompt reports the error and the action doesn't run.
 */
internal fun authenticateForKeyAccess(
    context: Context,
    title: String,
    description: String,
    onAuthenticated: () -> Unit
) {
    val activity = context.findFragmentActivity() ?: return

    if (hasNoDeviceLock(BiometricManager.from(context).canAuthenticate(KEY_ACCESS_AUTHENTICATORS))) {
        onAuthenticated()
        return
    }

    val callback = object : BiometricPrompt.AuthenticationCallback() {
        override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
            onAuthenticated()
        }

        override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
            if (errorCode != BiometricPrompt.ERROR_USER_CANCELED &&
                errorCode != BiometricPrompt.ERROR_NEGATIVE_BUTTON
            ) {
                Toast.makeText(context, context.getString(R.string.settings_auth_failed, errString), Toast.LENGTH_SHORT).show()
            }
        }
    }

    val promptInfo = BiometricPrompt.PromptInfo.Builder()
        .setTitle(title)
        .setDescription(description)
        .setAllowedAuthenticators(KEY_ACCESS_AUTHENTICATORS)
        .build()

    BiometricPrompt(activity, ContextCompat.getMainExecutor(context), callback).authenticate(promptInfo)
}

/** QR code for an nsec or ncryptsec. Nothing overlays the code: an ncryptsec is dense already. */
@Composable
internal fun KeyQrDialog(
    key: String,
    title: String,
    warning: String,
    contentDescription: String,
    onDismiss: () -> Unit
) {
    val qrCode = remember(key) { keyQrBitmap(key).asImageBitmap() }

    AlertDialog(
        onDismissRequest = onDismiss,
        properties = SecureDialogProperties,
        title = { Text(title) },
        text = {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = warning,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
                Spacer(Modifier.height(16.dp))
                Image(
                    bitmap = qrCode,
                    contentDescription = contentDescription,
                    filterQuality = FilterQuality.None,
                    modifier = Modifier
                        .widthIn(max = 280.dp)
                        .fillMaxWidth()
                        .aspectRatio(1f)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color.White)
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.btn_done)) }
        }
    )
}

private fun keyQrBitmap(key: String): Bitmap {
    val hints = mapOf(EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M)
    val matrix = QRCodeWriter().encode(key, BarcodeFormat.QR_CODE, 768, 768, hints)
    val pixels = IntArray(matrix.width * matrix.height) { i ->
        if (matrix[i % matrix.width, i / matrix.width]) AndroidColor.BLACK else AndroidColor.WHITE
    }
    return Bitmap.createBitmap(pixels, matrix.width, matrix.height, Bitmap.Config.RGB_565)
}
