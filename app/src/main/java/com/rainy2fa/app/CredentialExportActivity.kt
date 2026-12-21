package com.rainy2fa.app

import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.view.Gravity
import android.view.WindowManager.LayoutParams.FLAG_SECURE
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.TextView
import android.widget.Toast
import androidx.activity.addCallback
import androidx.annotation.RequiresApi
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.credentials.providerevents.IntentHandler
import androidx.credentials.providerevents.exception.ImportCredentialsCancellationException
import androidx.credentials.providerevents.exception.ImportCredentialsException
import androidx.credentials.providerevents.exception.ImportCredentialsSystemErrorException
import androidx.credentials.providerevents.exception.ImportCredentialsUnknownCallerException
import androidx.credentials.providerevents.transfer.CredentialTypes
import androidx.credentials.providerevents.transfer.ImportCredentialsResponse
import androidx.credentials.providerevents.transfer.ProviderImportCredentialsRequest
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withResumed
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import kotlin.coroutines.resume

/** Public entry point for the AndroidX credential picker. No WebView bridge or exported data cache. */
internal class CredentialExportActivity : FragmentActivity() {
    private var dialog: AlertDialog? = null
    private var approved = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(FLAG_SECURE)
        setResult(RESULT_OK, errorIntent(ImportCredentialsCancellationException()))
        if (savedInstanceState != null) {
            // Never retry a transfer after process death. It might already have been delivered.
            if (savedInstanceState.getBoolean("sending")) return fail("导出结果未确认，请先在接收应用里核对。")
            return finish()
        }
        if (Build.VERSION.SDK_INT < 34 ||
            intent.action != "androidx.identitycredentials.action.IMPORT_CREDENTIALS") return reject()
        val request = runCatching { IntentHandler.retrieveProviderImportCredentialsRequest(intent) }
            .getOrNull() ?: return reject()
        if (!trusted(request)) return reject()
        onBackPressedDispatcher.addCallback(this) { if (!approved) finish() }
        showStatus("正在验证身份…")
        if (BiometricManager.from(this).canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG)
            != BiometricManager.BIOMETRIC_SUCCESS) return fail("请先在系统设置中启用可用的强生物识别。")
        val prompt = BiometricPrompt(this, ContextCompat.getMainExecutor(this),
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    if (!isFinishing && !isDestroyed) preview(request)
                }
                override fun onAuthenticationError(code: Int, message: CharSequence) {
                    finish() // Default result is cancellation, not a successful empty transfer.
                }
            })
        prompt.authenticate(BiometricPrompt.PromptInfo.Builder()
            .setTitle("验证后预览要导出的账号")
            .setSubtitle("接收应用：${request.callingAppInfo.packageName}")
            .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
            .setNegativeButtonText("取消").build())
    }

    private fun showStatus(message: String) {
        setContentView(TextView(this).apply {
            gravity = Gravity.CENTER
            textSize = 17f
            setBackgroundColor(0xfffff0f5.toInt())
            setTextColor(0xff84445a.toInt())
            text = message
        })
    }

    @RequiresApi(34)
    @Suppress("DEPRECATION")
    private fun trusted(request: ProviderImportCredentialsRequest): Boolean = runCatching {
        if (!ExportRegistry.accepts(this, request.credId) ||
            CredentialTypes.CREDENTIAL_TYPE_TOTP !in request.request.credentialTypes) return false
        // Intent extras alone are not proof. Bind the displayed recipient to the actual writer URI.
        val uri = request.uri
        val caller = request.callingAppInfo
        val authority = uri.authority ?: return false
        if (uri.scheme != "content" || '@' in authority || caller.packageName == packageName) return false
        if (checkUriPermission(uri, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            != PackageManager.PERMISSION_GRANTED) return false
        val owner = packageManager.resolveContentProvider(authority, 0) ?: return false
        if (owner.packageName != caller.packageName) return false
        val installed = packageManager.getPackageInfo(owner.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            .signingInfo?.apkContentsSigners?.toSet() ?: return false
        installed.isNotEmpty() && installed == caller.signingInfo.apkContentsSigners.toSet()
    }.getOrDefault(false)

    @RequiresApi(34)
    private fun preview(request: ProviderImportCredentialsRequest) {
        lifecycleScope.launch {
            try {
                lifecycle.withResumed { check(!isFinishing && trusted(request)) }
                showStatus("正在读取本机验证码…")
                val rows = withTimeoutOrNull(10000) { readAccounts() } ?: return@launch fail("无法读取本机账号。")
                val data = withContext(Dispatchers.Default) {
                    require(rows.length <= 4 * 1024 * 1024)
                    CxfTotp.export(JSONArray(rows), packageName, getString(R.string.app_name))
                }
                if (data.count == 0) return@launch fail("本机没有可导出的动态验证码。")
                lifecycle.withResumed {
                    if (isFinishing || !trusted(request)) return@withResumed reject()
                    val message = buildString {
                        append("将把 ${data.count} 个验证码账号交给：\n${request.callingAppInfo.packageName}")
                        append("\n\n接收方将获得生成验证码的密钥。只在你信任这个应用时继续。本机账号会保留。")
                        if (data.skipped > 0) append("\n另有 ${data.skipped} 个无效或不支持的账号将跳过。")
                    }
                    dialog = AlertDialog.Builder(this@CredentialExportActivity)
                        .setTitle("确认导出全部有效账号？").setMessage(message)
                        .setOnCancelListener { finish() }
                        .setNegativeButton("取消") { _, _ -> finish() }
                        .setPositiveButton("确认导出") { _, _ -> send(request, data) }
                        .create().apply {
                            window?.addFlags(FLAG_SECURE)
                            show()
                            getButton(AlertDialog.BUTTON_POSITIVE).filterTouchesWhenObscured = true
                        }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                fail("无法读取账号，请检查账号格式和数量。")
            }
        }
    }

    // Use the exact same file origin as MainActivity without running index.html's scripts.
    // No second copy of the account database is persisted or sent through an Intent.
    private suspend fun readAccounts(): String {
        val web = WebView(this)
        try {
            web.settings.apply {
                javaScriptEnabled = false
                domStorageEnabled = true
                allowContentAccess = false
                allowFileAccess = false // android_asset is still available
                blockNetworkLoads = true
            }
            val page = "file:///android_asset/index.html"
            return suspendCancellableCoroutine { result ->
                web.webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView, url: String) {
                        if (!result.isActive || url != page || view.url != page) return
                        view.settings.javaScriptEnabled = true
                        val read = "(() => { try { return JSON.parse(localStorage.getItem('2fa_accounts') || '[]'); } catch (_) { return null; } })()"
                        view.evaluateJavascript(read) {
                            if (result.isActive) result.resume(it ?: "null")
                        }
                    }
                }
                web.loadUrl(page)
            }
        } finally {
            web.stopLoading()
            web.destroy()
        }
    }

    @RequiresApi(34)
    private fun send(request: ProviderImportCredentialsRequest, data: CxfTotp.Export) {
        if (approved) return
        if (isFinishing || !trusted(request)) return reject()
        // From here a blocking provider write may complete even after a lifecycle interruption.
        approved = true
        setResult(RESULT_OK, errorIntent(ImportCredentialsSystemErrorException("Delivery unconfirmed")))
        showStatus("正在传输验证码账号，请稍候…")
        lifecycleScope.launch {
            try {
                val result = Intent()
                withContext(Dispatchers.IO) {
                    val response = ImportCredentialsResponse(data.json)
                    check(trusted(request))
                    // AndroidX writes the CXF directly to the importer's temporarily granted URI.
                    IntentHandler.setImportCredentialsResponse(this@CredentialExportActivity, request.uri, result, response)
                }
                setResult(RESULT_OK, result)
                finish()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                fail("未能完成导出，请在接收应用里核对结果。")
            }
        }
    }

    private fun errorIntent(error: ImportCredentialsException) = Intent().also {
        IntentHandler.setImportCredentialsException(it, error)
    }

    private fun reject() {
        setResult(RESULT_OK, errorIntent(ImportCredentialsUnknownCallerException()))
        finish()
    }

    private fun fail(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        setResult(RESULT_OK, errorIntent(ImportCredentialsSystemErrorException()))
        finish()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("sending", approved)
        super.onSaveInstanceState(outState)
    }

    override fun onStop() {
        super.onStop()
        if (!approved && !isFinishing) finish()
    }

    override fun onDestroy() {
        dialog?.dismiss()
        dialog = null
        super.onDestroy()
    }
}
