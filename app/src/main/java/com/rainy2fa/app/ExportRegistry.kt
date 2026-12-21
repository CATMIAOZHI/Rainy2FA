package com.rainy2fa.app

import android.content.Context
import android.os.Build
import androidx.annotation.MainThread
import androidx.annotation.RequiresApi
import androidx.core.graphics.drawable.toBitmap
import androidx.credentials.providerevents.ProviderEventsManager
import androidx.credentials.providerevents.transfer.ClearExportRequest
import androidx.credentials.providerevents.transfer.CredentialTypes
import androidx.credentials.providerevents.transfer.ExportEntry
import androidx.credentials.providerevents.transfer.RegisterExportRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/** Only a verifier is kept on disk. The selector ID is never reused as a CXF identifier. */
@RequiresApi(26)
internal object ExportId {
    fun random(): String = Base64.getUrlEncoder().withoutPadding()
        .encodeToString(ByteArray(32).also(SecureRandom()::nextBytes))

    fun digest(id: String): String = Base64.getUrlEncoder().withoutPadding().encodeToString(
        MessageDigest.getInstance("SHA-256").digest(id.toByteArray())
    )

    fun matches(enabled: Boolean, verifier: String?, candidate: String): Boolean =
        enabled && verifier != null && candidate.length == 43 &&
            MessageDigest.isEqual(verifier.toByteArray(), digest(candidate).toByteArray())
}

/** Registration must outlive MainActivity. Serialize Play Services calls, invalidate locally first. */
internal object ExportRegistry {
    private const val ENABLED = "enabled"
    private const val VERIFIER = "id_verifier"
    private const val PUBLISHED = "may_be_registered"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val operations = Mutex()
    private var revision = 0L

    private fun preferences(context: Context) =
        context.getSharedPreferences("credential_exchange", Context.MODE_PRIVATE)

    @RequiresApi(26)
    fun accepts(context: Context, id: String): Boolean {
        val prefs = preferences(context)
        return ExportId.matches(prefs.getBoolean(ENABLED, false), prefs.getString(VERIFIER, null), id)
    }

    @MainThread
    fun update(context: Context, toggle: Boolean?, hasAccounts: Boolean, status: (Boolean, String) -> Unit) {
        if (Build.VERSION.SDK_INT < 34) {
            return status(false, "需要 Android 14 及以上和新版 Google Play 服务。")
        }
        val app = context.applicationContext
        val prefs = preferences(app)
        val enabled = toggle ?: prefs.getBoolean(ENABLED, false)
        val publish = enabled && hasAccounts
        val dirty = prefs.getBoolean(PUBLISHED, false)
        val version = ++revision
        if (!enabled && !dirty && !prefs.getBoolean(ENABLED, false)) {
            return status(false, "已关闭，不在其他应用的导入列表中显示。")
        }

        // Revoke the previous ID even if the platform is offline or a registration is in flight.
        prefs.edit().putBoolean(ENABLED, enabled).remove(VERIFIER)
            .putBoolean(PUBLISHED, dirty || publish).apply()
        status(enabled, if (publish) "正在注册…" else "正在更新…")
        scope.launch {
            operations.withLock {
                if (version != revision) return@withLock
                try {
                    if (publish) {
                        val id = ExportId.random()
                        val request = withContext(Dispatchers.IO) {
                            val icon = app.packageManager.getApplicationIcon(app.applicationInfo).toBitmap(32, 32)
                            val entry = ExportEntry(
                                id, app.getString(R.string.app_name), "本机动态验证码", icon,
                                setOf(CredentialTypes.CREDENTIAL_TYPE_TOTP)
                            )
                            RegisterExportRequest.create(app, listOf(entry))
                        }
                        if (version != revision) return@withLock
                        ProviderEventsManager.create(app).registerExport(request)
                        if (version != revision) return@withLock
                        prefs.edit().putString(VERIFIER, ExportId.digest(id)).apply()
                        status(true, "请在接收应用中选择雨晴 2FA。每次导出都需要生物识别和你的确认。")
                    } else {
                        if (dirty || toggle == false) {
                            ProviderEventsManager.create(app).clearExport(ClearExportRequest())
                        }
                        if (version != revision) return@withLock
                        prefs.edit().putBoolean(PUBLISHED, false).apply()
                        status(enabled, if (enabled) "添加账号后才会在其他应用中显示。" else "已关闭。")
                    }
                } catch (_: Exception) {
                    if (version != revision) return@withLock
                    // Keep PUBLISHED so a later startup will retry removing any stale selector entry.
                    prefs.edit().putBoolean(ENABLED, false).remove(VERIFIER).apply()
                    status(false, if (publish) "注册失败，请更新 Google Play 服务后重试。"
                        else "本机已禁止导出。系统列表暂未更新，下次启动时重试。")
                }
            }
        }
    }
}
