package com.rainy2fa.app

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CredentialExportTest {
    private fun account(name: String) = JSONObject().put("issuer", name).put("label", "Example")
        .put("secret", "mzxw 6ytboi======").put("createdAt", 12345).put("notes", "not exported")

    @Test fun defaultsAndNonstandardSettingsRoundTrip() {
        val rows = JSONArray().put(account("Default"))
            .put(account("Work").put("period", 60).put("digits", 8).put("algorithm", "SHA256"))
            .put(account("Personal").put("period", 45).put("digits", 7).put("algorithm", "sha512"))
        val export = CxfTotp.export(rows, "com.example.test", "Example")
        assertEquals(3, export.count)
        assertEquals(0, export.skipped)
        assertFalse(export.json.contains("not exported"))
        val root = JSONObject(export.json)
        assertEquals(1, root.getJSONObject("version").getInt("major"))
        assertEquals(0, root.getJSONObject("version").getInt("minor"))
        assertEquals("com.example.test", root.getString("exporterRpId"))
        assertEquals("Example", root.getString("exporterDisplayName"))
        assertTrue(root.getLong("timestamp") in 1..System.currentTimeMillis() / 1000L)
        val vault = root.getJSONArray("accounts").getJSONObject(0)
        assertEquals("", vault.getString("email"))
        assertEquals("", vault.getString("username"))
        assertEquals(0, vault.getJSONArray("collections").length())
        val items = vault.getJSONArray("items")
        val ids = mutableSetOf(vault.getString("id"))
        for (i in 0 until items.length()) {
            val item = items.getJSONObject(i)
            assertTrue(ids.add(item.getString("id")))
            assertEquals(1, item.getJSONArray("credentials").length())
            assertEquals("totp", item.getJSONArray("credentials").getJSONObject(0).getString("type"))
        }
        assertTrue(ids.all { it.matches(Regex("[A-Za-z0-9_-]{22}")) })
        val preview = CxfTotp.parse(export.json, JSONArray())
        assertEquals(3, preview.entries.length())
        val standard = preview.entries.getJSONObject(0)
        assertEquals(3, standard.length())
        assertEquals("MZXW6YTBOI", standard.getString("secret"))
        assertEquals("Example", standard.getString("label"))
        for (i in 1..2) {
            val expected = rows.getJSONObject(i)
            val actual = preview.entries.getJSONObject(i)
            assertEquals(expected.getString("issuer"), actual.getString("issuer"))
            assertEquals(expected.getInt("period"), actual.getInt("period"))
            assertEquals(expected.getInt("digits"), actual.getInt("digits"))
            assertEquals(expected.getString("algorithm").lowercase(), actual.getString("algorithm"))
        }
    }

    @Test fun malformedRowsAreCountedAndOmitted() {
        val rows = JSONArray().put(account("One"))
            .put(account("Two").put("period", 0)).put(account("Three").put("digits", 11))
            .put(account("Four").put("algorithm", "steam")).put(account("Five").put("secret", "0O"))
            .put(JSONObject.NULL).put(account("Six").put("period", JSONObject.NULL))
        val export = CxfTotp.export(rows, "com.example.test", "Test")
        assertEquals(1, export.count)
        assertEquals(6, export.skipped)
        assertEquals(0, CxfTotp.export(JSONArray(), "com.example.test", "Test").count)
    }

    @Test fun entryIdMustBeEnabledRegisteredAndCurrent() {
        val id = ExportId.random()
        val verifier = ExportId.digest(id)
        assertTrue(ExportId.matches(true, verifier, id))
        assertFalse(ExportId.matches(true, verifier, ExportId.random()))
        assertFalse(ExportId.matches(false, verifier, id))
        assertFalse(ExportId.matches(true, null, id))
        assertFalse(ExportId.matches(true, verifier, ""))
        assertFalse(ExportId.matches(true, verifier, verifier))
        assertFalse(ExportId.matches(true, ExportId.digest(ExportId.random()), id))
    }
}
