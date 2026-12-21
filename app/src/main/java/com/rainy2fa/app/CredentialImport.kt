package com.rainy2fa.app

import android.app.AlertDialog
import android.content.Intent
import android.os.Build
import android.webkit.WebView
import android.widget.Toast
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.credentials.providerevents.ProviderEventsManager
import androidx.credentials.providerevents.exception.ImportCredentialsCancellationException
import androidx.credentials.providerevents.exception.ImportCredentialsException
import androidx.credentials.providerevents.exception.ImportCredentialsNoExportOptionException
import androidx.credentials.providerevents.exception.ImportCredentialsUnknownCallerException
import androidx.credentials.providerevents.transfer.CredentialTypes
import androidx.credentials.providerevents.transfer.ImportCredentialsRequest
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withResumed
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.coroutines.resume

/** A single, foreground-only import. Nothing is written to saved state or logged. */
internal class CredentialImport(private val activity: FragmentActivity) {
    // beta01 shares one cache file across all Activities in the process. Main thread only.
    private companion object {
        var busy = false
    }

    fun clearAbandonedTransfer() {
        if (!busy && Build.VERSION.SDK_INT >= 34) clearTransferFile()
    }

    // Defense in depth for process death or failed cleanup in AndroidX beta01 (UriUtils).
    // Never sweep the cache: the existing QR / backup paths are unrelated to this transfer.
    private fun clearTransferFile() {
        val file = File(activity.cacheDir, "import_export_temp/tempImportedCredentials")
        runCatching {
            val authority = activity.packageName + ".importexport.provider"
            val uri = FileProvider.getUriForFile(activity, authority, file)
            activity.revokeUriPermission(uri, Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }
        runCatching { file.delete() }
    }

    private val requirements = "需要 Android 14 及以上和新版 Google Play 服务，请确认来源应用支持导出验证码。"

    private fun notify(message: String) = Toast.makeText(activity, message, Toast.LENGTH_LONG).show()

    fun start(web: WebView) {
        if (!web.isLocalPage()) return
        if (busy) return notify("已有导入正在进行，请先完成或取消。")
        if (Build.VERSION.SDK_INT < 34) return notify(requirements)
        if (BiometricManager.from(activity).canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG)
            != BiometricManager.BIOMETRIC_SUCCESS) {
            return notify("导入前请先在系统设置里启用指纹等强生物识别，并确认可以使用。")
        }
        busy = true
        activity.lifecycleScope.launch {
            try {
                val preview = receive(web)
                activity.lifecycle.withResumed { check(web.isLocalPage()) }
                if (!confirm(preview)) return@launch
                if (!authenticate(preview.entries.length())) {
                    notify("未通过生物识别，已取消导入。")
                    return@launch
                }
                activity.lifecycle.withResumed { check(web.isLocalPage()) }
                // Recheck duplicates at commit time. Serialize as data, never as executable markup.
                val payload = JSONObject.quote(preview.entries.toString())
                val added = web.evaluate("window.mergeImportedTotp(JSON.parse($payload))").toIntOrNull()
                when {
                    added == null || added < 0 -> notify("无法保存，请检查存储空间或重新打开应用。")
                    added == 0 -> notify("账号已存在，没有新增验证码。")
                    else -> notify("已导入 $added 个验证码。")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: ImportCredentialsCancellationException) {
                notify("已取消导入。")
            } catch (_: ImportCredentialsNoExportOptionException) {
                notify("没有找到支持导出动态验证码的应用。$requirements")
            } catch (_: ImportCredentialsUnknownCallerException) {
                notify("来源应用未认可本应用，无法导入。")
            } catch (_: ImportCredentialsException) {
                notify("无法完成应用间导入。$requirements")
            } catch (_: Exception) {
                notify("导入失败，请检查来源数据格式和大小，或重新打开应用。")
            } finally {
                busy = false
            }
        }
    }

    private suspend fun receive(web: WebView): CxfTotp.Preview {
        val request = ImportCredentialsRequest(setOf(CredentialTypes.CREDENTIAL_TYPE_TOTP), emptySet())
        // AndroidX owns the temporary FileProvider URI and returns decoded CXF, not a URI.
        // beta01 skips cleanup on coroutine cancellation and can still read the file on return.
        // Let its callback finish before deleting the file, even if the Activity was destroyed.
        val json = try {
            withContext(NonCancellable) {
                ProviderEventsManager.create(activity).importCredentials(activity, request)
                    .response.responseJson
            }
        } finally {
            clearTransferFile()
        }
        currentCoroutineContext().ensureActive()
        val existing = web.evaluate("window.credentialImportKeys()")
        return withContext(Dispatchers.Default) { CxfTotp.parse(json, JSONArray(existing)) }
    }

    private fun WebView.isLocalPage() = isAttachedToWindow && url == "file:///android_asset/index.html" &&
        !activity.isFinishing && !activity.isDestroyed

    private suspend fun WebView.evaluate(script: String): String = suspendCancellableCoroutine { result ->
        check(isLocalPage())
        evaluateJavascript(script) { value -> if (result.isActive) result.resume(value ?: "null") }
    }

    private suspend fun confirm(preview: CxfTotp.Preview): Boolean = suspendCancellableCoroutine { result ->
        fun finish(approved: Boolean) { if (result.isActive) result.resume(approved) }
        val dialog = AlertDialog.Builder(activity)
            .setTitle("导入预览")
            .setMessage(preview.description())
            .setOnCancelListener { finish(false) }
            .apply {
                if (preview.entries.length() == 0) {
                    setPositiveButton("知道了") { _, _ -> finish(false) }
                } else {
                    setPositiveButton("验证并导入") { _, _ -> finish(true) }
                    setNegativeButton("取消") { _, _ -> finish(false) }
                }
            }.show()
        result.invokeOnCancellation { activity.runOnUiThread { dialog.dismiss() } }
    }

    private suspend fun authenticate(count: Int): Boolean = suspendCancellableCoroutine { result ->
        val prompt = BiometricPrompt(activity, ContextCompat.getMainExecutor(activity),
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(auth: BiometricPrompt.AuthenticationResult) {
                    if (result.isActive) result.resume(true)
                }
                override fun onAuthenticationError(code: Int, message: CharSequence) {
                    if (result.isActive) result.resume(false)
                }
            })
        result.invokeOnCancellation { activity.runOnUiThread { prompt.cancelAuthentication() } }
        prompt.authenticate(BiometricPrompt.PromptInfo.Builder()
            .setTitle("确认导入 $count 个验证码")
            .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
            .setNegativeButtonText("取消")
            .build())
    }
}
