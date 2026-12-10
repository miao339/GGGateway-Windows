package com.gggateway.windows.runtime

import com.gggateway.gateway.*
import kotlinx.serialization.json.*
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import kotlin.test.*

class WindowsUpstreamDiagnosticsTest {
    private fun temporary(block: (Path) -> Unit) {
        val root = Files.createTempDirectory("gg-upstream-diagnostics-")
        try { block(root) } finally { root.toFile().deleteRecursively() }
    }

    @Test fun structuredCredentialsAreRemovedButGoogleErrorStructureAndTokenCountsRemain() {
        val body = cleanWindowsDiagnosticResponse(WindowsDiagnosticOperation.ListModels, """{
            "error":{"code":403,"message":"Google original message","status":"PERMISSION_DENIED"},
            "credentials":{"cookie":"synthetic-cookie"},"headers":{"Set-Cookie":"synthetic-update"},
            "access_token":"synthetic-access","apiKey":"synthetic-key","totalTokenCount":27,
            "nested":[{"authorization":"Bearer synthetic-bearer"},{"message":"SAPISID=synthetic-sid"},
                {"name":"SAPISID","value":"synthetic-cookie-entry","domain":".google.com","path":"/"}]
        }""")
        assertEquals("脱敏", body.bodyDisposition)
        val raw = assertNotNull(body.rawResponse)
        assertFalse(raw.contains("synthetic-"))
        val data = Json.parseToJsonElement(raw).jsonObject
        assertEquals("Google original message", data["error"]!!.jsonObject["message"]!!.jsonPrimitive.content)
        assertEquals(27, data["totalTokenCount"]!!.jsonPrimitive.int)
        assertEquals("PERMISSION_DENIED", data["error"]!!.jsonObject["status"]!!.jsonPrimitive.content)
    }

    @Test fun authenticationBodiesAndMalformedJsonNeverBecomeRawDiagnosticsAndUtf8LimitIsExact() {
        assertNull(cleanWindowsDiagnosticResponse(WindowsDiagnosticOperation.AccountPage, "sensitive account metadata").rawResponse)
        val sparse = """)]}'""" + "\n" + """[,[9,"User location is not supported for the API use."]]"""
        assertEquals(sparse, cleanWindowsDiagnosticResponse(WindowsDiagnosticOperation.ListModels, sparse).rawResponse)
        val key = "AIza" + "x".repeat(35)
        val rejected = cleanWindowsDiagnosticResponse(WindowsDiagnosticOperation.ListModels, "API key $key was rejected")
        assertEquals("API key <redacted> was rejected", rejected.rawResponse)
        assertNull(cleanWindowsDiagnosticResponse(WindowsDiagnosticOperation.ListModels, "<!doctype html><input value='synthetic-secret'>").rawResponse)
        val rotation = cleanWindowsDiagnosticResponse(WindowsDiagnosticOperation.CookieRotation, "{\"ok\":true}")
        assertNull(rotation.rawResponse)
        assertEquals("凭证安全原因不保存响应正文", rotation.bodyDisposition)
        val localPause = cleanWindowsDiagnosticResponse(WindowsDiagnosticOperation.LocalPause, null)
        assertNull(localPause.rawResponse)
        assertEquals("未发送请求（本地拦截）", localPause.bodyDisposition)
        assertNull(cleanWindowsDiagnosticResponse(WindowsDiagnosticOperation.ListModels, "{\"apiKey\":\"unfinished").rawResponse)
        assertEquals("无响应", cleanWindowsDiagnosticResponse(WindowsDiagnosticOperation.ListModels, null).bodyDisposition)
        val text = assertNotNull(cleanWindowsDiagnosticResponse(WindowsDiagnosticOperation.ListModels, "报错".repeat(20_000)).rawResponse)
        assertTrue(text.toByteArray().size <= 64 * 1024)
        assertFalse(text.contains('\uFFFD'))
    }

    @Test fun diagnosticsShareGenerationBudgetAndNeverEvictAnActiveGeneration() = temporary { root ->
        var now = 1_000L
        val retention = WindowsResultRetention(root, maxBytes = 2_100, nowMillis = { now++ })
        val store = WindowsResultStore(root, retention = retention)
        val old = UUID.randomUUID().toString(); retention.begin(old)
        retention.write(old, 1_300) { Files.write(root.resolve(old).resolve("raw.bin"), ByteArray(1_300)) }; retention.finish(old)
        val id = assertNotNull(store.diagnostics.save(WindowsDiagnosticOperation.ListModels, 403, "x".repeat(1_500), "本地解释"))
        assertFalse(Files.exists(root.resolve(old)))
        assertTrue(retention.usageBytes() <= 2_100)
        assertTrue(store.list().isEmpty())
        assertEquals("本地解释", store.diagnostics.detail(id)["localNote"]!!.jsonPrimitive.content)
        val active = UUID.randomUUID().toString(); retention.begin(active)
        retention.write(active, 1_400) { Files.write(root.resolve(active).resolve("raw.bin"), ByteArray(1_400)) }
        assertNull(store.diagnostics.save(WindowsDiagnosticOperation.ListModels, 200, "x".repeat(1_500), "不得影响上游"))
        assertTrue(Files.exists(root.resolve(active).resolve("raw.bin")))
        assertTrue(retention.usageBytes() <= 2_100)
        retention.finish(active); store.close()
    }

    @Test fun paginationExcludesBodiesAndClearUsesTheSharedPersistent24HourQueue() = temporary { root ->
        var now = 1_000L
        val retention = WindowsResultRetention(root, nowMillis = { now++ })
        val store = WindowsResultStore(root, retention = retention)
        val ids = (1..12).map { index -> assertNotNull(store.diagnostics.save(WindowsDiagnosticOperation.GetAiStudioBenefitTier,
            200, "[1,$index]", "本地注释 $index")) }
        assertEquals(10, store.diagnostics.page(1)["records"]!!.jsonArray.size)
        assertEquals(2, store.diagnostics.page(2)["records"]!!.jsonArray.size)
        assertTrue(store.diagnostics.page(1)["records"]!!.jsonArray.none { it.jsonObject.containsKey("rawResponse") })
        assertTrue(store.page()["records"]!!.jsonArray.isEmpty())
        assertEquals(12, store.clearAll()["cleared"]!!.jsonPrimitive.int)
        assertEquals(0, store.diagnostics.page()["total"]!!.jsonPrimitive.int)
        assertEquals(404, assertFailsWith<GatewayFailure> { store.diagnostics.detail(ids.first()) }.status)
        assertTrue(Files.exists(root.resolve(ids.first())))
        now += 24L * 60 * 60 * 1_000; store.maintain()
        assertFalse(Files.exists(root.resolve(ids.first()))); store.close()
    }
}
