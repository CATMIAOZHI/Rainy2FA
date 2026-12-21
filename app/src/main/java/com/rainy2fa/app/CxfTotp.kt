package com.rainy2fa.app

import org.json.JSONArray
import org.json.JSONObject

/** CXF 1.0 §3.3.16. Only the fields needed by the local TOTP engine may leave this parser. */
internal object CxfTotp {
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
    private val whiteSpace = Regex("\\s")
    private val controls = Regex("[\\p{Cc}\\p{Cf}\\u2028\\u2029]")

    class Preview {
        val entries = JSONArray()
        var unsupported = 0
        var malformed = 0
        var duplicates = 0
        var other = 0

        fun description() = buildString {
            val count = entries.length()
            append(if (count == 0) "没有可新增的验证码。" else "将新增 $count 个验证码，保留已有账号。")
            if (duplicates > 0) append("\n跳过重复账号：$duplicates")
            if (unsupported > 0) append("\n不支持的算法：$unsupported")
            if (malformed > 0) append("\n数据不完整或参数无效：$malformed")
            if (other > 0) append("\n其他类型的凭据：$other")
            if (count > 0) append("\n\n待导入：")
            for (i in 0 until minOf(count, 12)) {
                val entry = entries.getJSONObject(i)
                val name = listOf(entry.getString("issuer"), entry.getString("label"))
                    .filter(String::isNotEmpty).joinToString(" · ")
                append("\n• ${name.take(100)}")
            }
            if (count > 12) append("\n另有 ${count - 12} 个账号")
        }
    }

    private fun JSONObject.text(key: String): String =
        (opt(key) as? String)?.replace(controls, " ")?.trim().orEmpty()

    private fun JSONObject.integer(key: String): Int? = (opt(key) as? Number)?.toString()?.toIntOrNull()

    private fun canonical(secret: String) = secret.replace(whiteSpace, "").trimEnd('=').uppercase()

    // Reject bad padding, incomplete bytes and non-zero trailing bits rather than minting a wrong OTP.
    private fun base32(raw: String): String? {
        if (raw.length !in 2..2048 || raw.any { it !in 'A'..'Z' && it !in 'a'..'z' && it !in '2'..'7' && it != '=' }) return null
        val value = canonical(raw)
        if (value.isEmpty() || value.any { it !in ALPHABET }) return null
        val pad = raw.length - value.length
        if (pad > 0 && (pad > 6 || raw.length % 8 != 0)) return null
        val unused = value.length * 5 % 8
        if (unused > 4 || ALPHABET.indexOf(value.last()) % (1 shl unused) != 0) return null
        return value
    }

    fun parse(json: String, existing: JSONArray): Preview {
        require(json.length <= 4 * 1024 * 1024)
        val root = JSONObject(json)
        require(root.getJSONObject("version").integer("major") == 1)
        val seen = HashSet<Pair<String, String>>()
        for (i in 0 until existing.length()) {
            val pair = existing.getJSONArray(i)
            seen.add(pair.getString(0).trim().lowercase() to canonical(pair.getString(1)))
        }
        val preview = Preview()
        val accounts = root.getJSONArray("accounts")
        for (a in 0 until accounts.length()) {
            val items = accounts.optJSONObject(a)?.optJSONArray("items")
            if (items == null) { preview.malformed++; continue }
            for (i in 0 until items.length()) {
                val item = items.optJSONObject(i)
                val credentials = item?.optJSONArray("credentials")
                if (credentials == null) { preview.malformed++; continue }
                for (j in 0 until credentials.length()) {
                    val c = credentials.optJSONObject(j)
                    if (c == null || c.opt("type") !is String) { preview.malformed++; continue }
                    if (c.opt("type") != "totp") { preview.other++; continue }
                    val algorithm = (c.opt("algorithm") as? String)?.lowercase()
                    if (algorithm !in setOf("sha1", "sha256", "sha512")) {
                        preview.unsupported++; continue
                    }
                    val secret = (c.opt("secret") as? String)?.let(::base32)
                    val period = c.integer("period")
                    val digits = c.integer("digits")
                    if (secret == null || period == null || period !in 1..65535 ||
                        digits == null || digits !in 1..10) {
                        preview.malformed++; continue
                    }
                    val issuer = c.text("issuer").ifBlank { item.text("title").ifBlank { "未知" } }
                    val label = c.text("username").ifBlank { item.text("username") }
                    if (issuer.length > 512 || label.length > 512) { preview.malformed++; continue }
                    if (!seen.add(issuer.lowercase() to secret)) { preview.duplicates++; continue }
                    val entry = JSONObject().put("issuer", issuer).put("label", label).put("secret", secret)
                    if (period != 30) entry.put("period", period)
                    if (digits != 6) entry.put("digits", digits)
                    if (algorithm != "sha1") entry.put("algorithm", algorithm)
                    preview.entries.put(entry)
                    require(preview.entries.length() <= 1000)
                }
            }
        }
        return preview
    }
}
