package com.rainy2fa.app

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CxfTotpTest {
    // RFC 4648 test data only.
    private fun valid() = JSONObject().put("type", "totp").put("secret", "MZXW6YTBOI======")
        .put("algorithm", "sha1").put("digits", 6).put("period", 30)

    private fun payload(vararg entries: JSONObject) = """{
        "version":{"major":1,"minor":0},"accounts":[{"items":[{
          "title":"Test","username":"Fallback","credentials":[${entries.joinToString()}]
        }]}]}
    """.trimIndent()

    @Test fun picksOnlyTotpAndHidesSecrets() {
        val other = JSONObject().put("type", "passkey").put("privateKey", "not-imported")
        val result = CxfTotp.parse(payload(other, valid(), JSONObject().put("type", "basic-auth")), JSONArray())
        assertEquals(2, result.other)
        assertEquals(1, result.entries.length())
        val row = result.entries.getJSONObject(0)
        assertEquals("Test", row.getString("issuer"))
        assertEquals("Fallback", row.getString("label"))
        assertEquals("MZXW6YTBOI", row.getString("secret"))
        assertEquals(3, row.length())
        assertFalse(result.description().contains("MZXW6"))
        assertFalse(result.entries.toString().contains("not-imported"))
    }

    @Test fun customSettingsAndMultipleAccounts() {
        val cred = valid().put("issuer", "Mail").put("username", "Me").put("period", 60)
            .put("digits", 8).put("algorithm", "sha512")
        val root = JSONObject(payload(valid()))
        root.getJSONArray("accounts").put(JSONObject(payload(cred)).getJSONArray("accounts").get(0))
        val result = CxfTotp.parse(root.toString(), JSONArray())
        val row = result.entries.getJSONObject(1)
        assertEquals("Mail", row.getString("issuer"))
        assertEquals("Me", row.getString("label"))
        assertEquals("sha512", row.getString("algorithm"))
        assertEquals(8, row.getInt("digits"))
        assertEquals(60, row.getInt("period"))
    }

    @Test fun rejectsInvalidParametersWithoutDroppingValidSiblings() {
        val result = CxfTotp.parse(payload(
            valid().put("algorithm", "steam"), valid().put("algorithm", JSONObject.NULL),
            valid().put("period", 0), valid().put("digits", 11), valid().put("digits", 6.5),
            valid().put("period", "30"), valid().put("secret", "MZXW6YTBOI="),
            valid().put("secret", "M1"), valid().put("secret", "MYAA="),
            valid().put("secret", "MZ"), valid().put("secret", "MZX"),
            valid().put("algorithm", "sha256")
        ), JSONArray())
        assertEquals(2, result.unsupported)
        assertEquals(9, result.malformed)
        assertEquals(1, result.entries.length())
        assertEquals("sha256", result.entries.getJSONObject(0).getString("algorithm"))
    }

    @Test fun deduplicatesAgainstStorageAndWithinBatch() {
        val existing = JSONArray().put(JSONArray().put(" test ").put("mzxw 6ytboi"))
        val result = CxfTotp.parse(payload(valid(), valid().put("issuer", "New"),
            valid().put("issuer", "NEW").put("username", "Other")), existing)
        assertEquals(1, result.entries.length())
        assertEquals(2, result.duplicates)
    }

    @Test(expected = IllegalArgumentException::class) fun rejectsUnknownMajorVersion() {
        CxfTotp.parse(payload(valid()).replace("\"major\":1", "\"major\":2"), JSONArray())
    }
}
