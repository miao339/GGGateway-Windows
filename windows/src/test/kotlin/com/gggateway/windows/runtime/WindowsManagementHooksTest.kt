package com.gggateway.windows.runtime

import com.gggateway.gateway.*
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*
import java.io.ByteArrayInputStream
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.test.*

class WindowsManagementHooksTest {
    private class Fixture(val root: Path, val runtime: WindowsRuntime, val key: String, val port: Int, val store: WindowsResultStore, val hooks: WindowsManagementHooks) {
        val client = HttpClient.newHttpClient()
        fun request(
            path: String,
            body: JsonObject? = null,
            bearer: Boolean = true,
            origin: String? = null,
            management: Boolean = false,
            headers: Map<String, String> = emptyMap(),
            method: String = if (body == null) "GET" else "POST",
        ): HttpResponse<String> {
            val builder = HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path"))
            if (bearer) builder.header("Authorization", "Bearer $key")
            if (management) builder.header("X-GGW-Management", "1")
            origin?.let { builder.header("Origin", it) }
            headers.forEach { (name, value) -> builder.header(name, value) }
            val payload = if (body == null) HttpRequest.BodyPublishers.noBody() else {
                builder.header("Content-Type", "application/json")
                HttpRequest.BodyPublishers.ofString(body.toString())
            }
            builder.method(method, payload)
            return client.send(builder.build(), HttpResponse.BodyHandlers.ofString())
        }

        fun seed(base: String = "gemini-4-argon", requested: String = "pg-$base"): Pair<String, JsonObject> {
            val id = UUID.randomUUID().toString()
            val request = buildJsonObject {
                put("model", requested); put("stream", false)
                put("messages", buildJsonArray { add(buildJsonObject { put("role", "user"); put("content", "synthetic message") }) })
                put("tools", buildJsonArray { add(buildJsonObject {
                    put("type", "function"); put("function", buildJsonObject {
                        put("name", "synthetic_tool"); put("parameters", buildJsonObject { put("type", "object") })
                    })
                }) })
            }
            val model = CatalogModel(base)
            val writer = store.begin(id, ApiProtocol.OPENAI, request, ModelSpec(requested, model))
            writer.wrap(ByteArrayInputStream("synthetic complete raw response".toByteArray())).use { it.readBytes() }
            val chunk = GenerationChunk(parts = listOf(
                buildJsonObject { put("text", "synthetic native reasoning"); put("thought", true); put("thoughtSignature", "synthetic-thought-proof") },
                buildJsonObject { put("text", "synthetic visible response") },
                buildJsonObject { put("functionCall", buildJsonObject {
                    put("id", "synthetic-call"); put("name", "synthetic_tool"); put("args", buildJsonObject { put("value", 7) })
                }); put("thoughtSignature", "synthetic-tool-proof") },
            ), finish = "STOP", usage = Usage(input = 3, output = 7, thoughts = 2, total = 12))
            runBlocking { writer.chunk(chunk); writer.delivered(chunk) }
            writer.finish(InvocationStatus.SUCCESS, 200, null)
            return id to request
        }

        fun operation(id: String, request: JsonObject, operationId: String = UUID.randomUUID().toString()): JsonObject = buildJsonObject {
            put("resultId", id); put("operationId", operationId); put("purpose", "regenerate")
            put("scope", buildJsonObject { put("chatId", "synthetic-chat"); put("characterAvatar", "synthetic-avatar.png"); put("groupId", ""); put("turnId", "synthetic-turn") })
            put("request", request)
        }
    }

    private fun test(account: Account? = null, metadata: (suspend (Int, String, WaaCookieBridge) -> WaaPageMetadata)? = null,
        directory: (suspend (String, Boolean) -> Boolean)? = null,
        directoryOutcome: (suspend (String, Boolean) -> WindowsDirectoryRefreshResult)? = null,
        block: suspend (Fixture) -> Unit): Unit = runBlocking {
        val root = Files.createTempDirectory("gg-windows-management-test-")
        val port = ServerSocket(0).use { it.localPort }
        val config = WindowsRuntimeConfig(port = port, proxyUrl = "http://127.0.0.1:9", signerExecutable = root.resolve("not-a-real-signer.exe").toString())
        val empty = WindowsPreferences(config = config, gateway = GatewayPreferences(
            config = GatewayConfig(port = port, apiKey = "synthetic-existing-local-key"),
        ))
        val initial = if (account == null) empty else empty.copy(
            gateway = empty.gateway.copy(accounts = listOf(account)),
            materials = listOf(WindowsStoredMaterial(account.id, account.revision, System.currentTimeMillis() + 60_000,
                "synthetic-agent", "synthetic-material-key")),
        )
        WindowsPreferencesStore(root).save(initial)
        val runtime = WindowsRuntime(root, metadataFetcher = metadata, directoryRefresh = directory, directoryRefreshOutcome = directoryOutcome)
        try {
            val hooks = WindowsManagementHooks(runtime, root)
            runtime.start(hooks)
            block(Fixture(root, runtime, initial.gateway.config.apiKey, port, hooks.store, hooks))
        } finally {
            runtime.close()
            Files.walk(root).use { it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }
    }

    @Test fun accountImportUsesInternalFirefoxWithOrWithoutTheLegacyField(): Unit {
        var probes = 0
        test(metadata = { index, agent, _ ->
            probes++
            assertEquals(2, index)
            assertEquals(EXPECTED_FIREFOX_USER_AGENT, agent)
            WaaPageMetadata("synthetic-material-key", "synthetic@example.invalid", index, Playground.chatUrl(index))
        }, directory = { _, _ -> true }) { fixture ->
            for (legacyField in listOf(false, true)) {
                val response = fixture.request("/__ggw/accounts/import", buildJsonObject {
                    put("cookieText", "SAPISID=synthetic-cookie")
                    put("authUser", 2)
                    if (legacyField) put("userAgent", "wrong-synthetic-browser")
                }, bearer = false, management = true)
                assertEquals(200, response.statusCode())
            }
            assertEquals(2, probes)
            val saved = WindowsPreferencesStore(fixture.root).load().materials
            assertEquals(listOf(EXPECTED_FIREFOX_USER_AGENT, EXPECTED_FIREFOX_USER_AGENT), saved.map { it.userAgent })
        }
    }

    @Test fun accountRefreshReturnsSafeLoginOrCookieErrorsAndPreservesTheExistingAccount(): Unit {
        val account = Account(id = "synthetic-refresh-account", enabled = false, signedIn = true,
            storedCookies = listOf(CookieSeed("SAPISID", "synthetic-secret-cookie", ".google.com")))
        test(account, metadata = { _, _, _ -> throw WaaFailure.AuthRequired("synthetic-secret-cookie") }) { fixture ->
            val result = fixture.request("/__ggw/accounts/${account.id}/refresh", buildJsonObject {}, bearer = false, management = true)
            assertEquals(401, result.statusCode())
            assertEquals("ACCOUNT_LOGIN_REQUIRED", Json.parseToJsonElement(result.body())["error"]["code"].text)
            assertFalse(result.body().contains("synthetic-secret"))
            val saved = WindowsPreferencesStore(fixture.root).load()
            assertTrue(saved.gateway.accounts.single().loginRequired)
            assertEquals(account.storedCookies, saved.gateway.accounts.single().storedCookies)
            assertEquals(account.revision, saved.materials.single().revision)
            assertFalse(fixture.runtime.materialStore.isEditing(account.id))
            val status = Json.parseToJsonElement(fixture.request("/__ggw/status", bearer = false, management = true).body())
            assertEquals(true, status["accounts"].items.single()["loginRequired"].boolean)
        }
        var networkCalls = 0
        test(account.copy(storedCookies = account.storedCookies.map { it.copy(expires = 1) }), metadata = { _, _, _ ->
            networkCalls++; error("metadata must not run for expired login cookies")
        }) { fixture ->
            val result = fixture.request("/__ggw/accounts/${account.id}/refresh", buildJsonObject {}, bearer = false, management = true)
            assertEquals(400, result.statusCode())
            assertEquals("ACCOUNT_COOKIES_INVALID", Json.parseToJsonElement(result.body())["error"]["code"].text)
            assertEquals(0, networkCalls)
            assertFalse(fixture.runtime.materialStore.isEditing(account.id))
            assertTrue(fixture.runtime.state.account(account.id)!!.loginRequired)
        }
    }

    @Test fun pageMetadataRefreshReturnsTheGoogleOriginalBesideTheLocalMessage(): Unit = runBlocking {
        val account = Account(id = "synthetic-page-error", enabled = false, signedIn = true,
            storedCookies = listOf(CookieSeed("SAPISID", "synthetic-page-cookie", ".google.com")))
        val original = "User location is not supported for the API use."
        test(account, metadata = { _, _, _ ->
            throw WaaFailure.HttpFailure("AI Studio 页面", 403, "无法加载页面元数据", "PERMISSION_DENIED", original)
        }) { fixture ->
            val response = fixture.request("/__ggw/accounts/" + account.id + "/refresh", buildJsonObject {}, bearer = false, management = true)
            assertEquals(502, response.statusCode())
            val error = Json.parseToJsonElement(response.body())["error"]
            assertEquals("Google 账号页面返回 HTTP 403，账号刷新未完成。", error["message"].text)
            assertEquals(403, error["googleError"]["httpStatus"].integer)
            assertEquals("PERMISSION_DENIED", error["googleError"]["status"].text)
            assertEquals(original, error["googleError"]["message"].text)
            assertFalse(response.body().contains("synthetic-page-cookie"))
            val diagnostics = Json.parseToJsonElement(fixture.request("/__ggw/diagnostics?page=1", bearer = false, management = true).body())["records"]!!.jsonArray
            val pageDiagnostic = diagnostics.map { it.jsonObject }.first { it["operation"]!!.jsonPrimitive.content == "AccountPage" }
            assertEquals(403, pageDiagnostic["httpStatus"]!!.jsonPrimitive.int)
            assertEquals(original, pageDiagnostic["googleError"]!!.jsonObject["message"]!!.jsonPrimitive.content)
            assertEquals("仅保存 Google 错误字段；页面正文未保存（可能含账号材料）", pageDiagnostic["bodyDisposition"]!!.jsonPrimitive.content)
        }
    }

    @Test fun directoryRefreshResponseKeepsGoogleErrorSeparateFromTheLocalMessage(): Unit = runBlocking {
        val account = Account(id = "synthetic-directory-error", enabled = false, signedIn = true,
            storedCookies = listOf(CookieSeed("SAPISID", "synthetic-cookie", ".google.com")))
        val original = "User location is not supported for the API use."
        test(account, metadata = { index, _, _ ->
            WaaPageMetadata("synthetic-material-key", "synthetic@example.invalid", index, Playground.chatUrl(index))
        }, directoryOutcome = { _, _ -> WindowsDirectoryRefreshResult(false,
            "账号会话已重新检查，但套餐或模型目录刷新失败；没有调用模型。",
            GoogleNativeErrorDetails(403, "PERMISSION_DENIED", original, 502)) }) { fixture ->
            val response = fixture.request("/__ggw/accounts/" + account.id + "/refresh", buildJsonObject {}, bearer = false, management = true)
            assertEquals(502, response.statusCode())
            val error = Json.parseToJsonElement(response.body())["error"]
            assertEquals("账号会话已重新检查，但套餐或模型目录刷新失败；没有调用模型。", error["message"].text)
            assertEquals(403, error["googleError"]["httpStatus"].integer)
            assertEquals("PERMISSION_DENIED", error["googleError"]["status"].text)
            assertEquals(original, error["googleError"]["message"].text)
            val imported = fixture.request("/__ggw/accounts/import", buildJsonObject {
                put("cookieText", "SAPISID=synthetic-import"); put("authUser", 0)
            }, bearer = false, management = true)
            assertEquals(200, imported.statusCode())
            val summary = Json.parseToJsonElement(imported.body())
            assertEquals(false, summary["directoryLoaded"].boolean)
            assertTrue(summary["localNote"].text.orEmpty().startsWith("账号已保存"))
            assertEquals(original, summary["googleError"]["message"].text)
            assertNotNull(fixture.runtime.state.account(summary["id"].text!!))
        }
    }
    @Test fun managementAndApiAuthenticationRemainSeparateAndSecretsStayOffStatus(): Unit = test { fixture ->
        assertEquals(200, fixture.request("/health", bearer = false).statusCode())
        assertEquals(401, fixture.request("/__ggw/status", bearer = false).statusCode())
        val status = fixture.request("/__ggw/status", bearer = false, management = true)
        assertEquals(200, status.statusCode())
        assertFalse(status.body().contains(fixture.key))
        assertEquals(403, fixture.request("/__ggw/status", management = true, origin = "https://untrusted.invalid").statusCode())
        assertEquals(401, fixture.request("/__ggw/connection", bearer = false, management = true, origin = "http://127.0.0.1:8008").statusCode())
        val connection = fixture.request("/__ggw/connection", bearer = false, management = true)
        assertEquals(fixture.key, Json.parseToJsonElement(connection.body())["apiKey"].text)
        assertEquals(200, fixture.request("/__ggw/results", origin = "http://127.0.0.1:8008").statusCode())
        assertFalse(Files.exists(fixture.root.resolve("signer-state")))
    }

    @Test fun onlyTheChosenTavernPortCanReadResultsWithAKey(): Unit = test { fixture ->
        val setting = "/__ggw/connection/replay-port"
        val results = "/__ggw/results"
        val newOrigin = "http://localhost:8123"
        val legacyOrigin = "http://127.0.0.1:8008"
        val change = buildJsonObject { put("port", 8123) }

        assertEquals(403, fixture.request(results, origin = newOrigin).statusCode())
        assertEquals(401, fixture.request(setting, change, origin = legacyOrigin, management = true, bearer = false).statusCode())
        assertEquals(200, fixture.request(setting, change, management = true, bearer = false).statusCode())
        assertEquals(8123, WindowsPreferencesStore(fixture.root).load().replayTavernPort)
        val preflight = fixture.request(results, origin = newOrigin, method = "OPTIONS", bearer = false)
        assertEquals(204, preflight.statusCode())
        assertEquals(newOrigin, preflight.headers().firstValue("Access-Control-Allow-Origin").orElse(null))
        assertEquals(401, fixture.request(results, origin = newOrigin, bearer = false).statusCode())
        assertEquals(200, fixture.request(results, origin = newOrigin).statusCode())
        assertEquals(403, fixture.request(results, origin = legacyOrigin).statusCode())
        assertEquals(401, fixture.request("/__ggw/connection", origin = newOrigin, management = true, bearer = false).statusCode())
        for (bad in listOf(JsonPrimitive(0), JsonPrimitive(65536), JsonPrimitive("8123"), JsonPrimitive(1.5))) {
            assertEquals(400, fixture.request(setting, buildJsonObject { put("port", bad) }, management = true).statusCode())
        }
        assertEquals(8123, fixture.runtime.replayTavernPort)
        assertEquals(200, fixture.request(setting, buildJsonObject { put("port", 80) }, management = true).statusCode())
        assertEquals(200, fixture.request(results, origin = "http://[::1]").statusCode())
        assertEquals(200, fixture.request(setting, buildJsonObject { put("port", JsonNull) }, management = true).statusCode())
        assertNull(WindowsPreferencesStore(fixture.root).load().replayTavernPort)
        assertEquals(403, fixture.request(results, origin = "http://[::1]").statusCode())
        assertEquals(200, fixture.request(results, bearer = false, management = true).statusCode())
    }

    @Test fun localRegionResumeIsManagementOnlyAndDoesNotSendAnUpstreamRequest(): Unit = test { fixture ->
        fixture.runtime.state.update { it.copy(regionPause = "synthetic local region pause") }
        val status = fixture.request("/__ggw/status", bearer = false, management = true)
        assertEquals(200, status.statusCode())
        val statusJson = Json.parseToJsonElement(status.body())
        assertEquals(true, statusJson["regionPaused"].boolean, status.body())
        assertEquals("synthetic local region pause", statusJson["regionPause"].text)
        assertEquals(401, fixture.request("/__ggw/region/resume", buildJsonObject {}, bearer = false).statusCode())
        assertEquals(403, fixture.request("/__ggw/region/resume", buildJsonObject {}, bearer = false, management = true,
            origin = "https://untrusted.invalid").statusCode())

        val resumed = fixture.request("/__ggw/region/resume", buildJsonObject {}, bearer = false, management = true)
        assertEquals(200, resumed.statusCode())
        val resumedJson = Json.parseToJsonElement(resumed.body())
        assertEquals(true, resumedJson["resumed"].boolean)
        assertEquals(false, resumedJson["networkRequestSent"].boolean)
        assertNull(fixture.runtime.state.snapshot.regionPause)
        assertNull(WindowsPreferencesStore(fixture.root).load().gateway.regionPause)
        assertEquals(false, Json.parseToJsonElement(fixture.request("/__ggw/status", bearer = false, management = true).body())
            ["regionPaused"].boolean)
    }

    @Test fun upstreamDiagnosticsAreAvailableOnlyToTheLocalManagementPage(): Unit = test { fixture ->
        val id = assertNotNull(fixture.store.diagnostics.save(WindowsDiagnosticOperation.ListModels, 403,
            """{"error":{"message":"synthetic Google denial"},"cookie":"synthetic-secret"}""",
            "Google 返回错误，本地未切换账号。"))
        assertEquals(401, fixture.request("/__ggw/diagnostics", bearer = false).statusCode())
        assertEquals(404, fixture.request("/__ggw/diagnostics", bearer = true).statusCode())
        assertEquals(403, fixture.request("/__ggw/diagnostics", bearer = false, management = true,
            origin = "https://untrusted.invalid").statusCode())
        val page = fixture.request("/__ggw/diagnostics?page=1", bearer = false, management = true)
        assertEquals(200, page.statusCode())
        val row = Json.parseToJsonElement(page.body())["records"]!!.jsonArray.single().jsonObject
        assertEquals(id, row["id"]!!.jsonPrimitive.content)
        assertFalse(row.containsKey("rawResponse"))
        val detail = Json.parseToJsonElement(fixture.request("/__ggw/diagnostics/$id", bearer = false, management = true).body())
        assertTrue(detail["rawResponse"]!!.jsonPrimitive.content.contains("synthetic Google denial"))
        assertFalse(detail.toString().contains("synthetic-secret"))
    }

    @Test fun updateRequiresSameOriginManagementAndCannotSupplyUrls(): Unit = test { f ->
        val base = "/__ggw/update"
        val origin = "http://127.0.0.1:" + f.port
        val empty = buildJsonObject {}
        assertEquals(401, f.request(base, bearer = false).statusCode())
        assertNotEquals(200, f.request(base).statusCode())
        assertEquals(403, f.request("$base/check", empty, management = true).statusCode())
        assertEquals(403, f.request("$base/check", empty, origin = "https://example.com", management = true).statusCode())
        assertEquals(400, f.request("$base/install", buildJsonObject { put("url", "https://example.com") },
            origin = origin, management = true).statusCode())
        val state = f.request("$base/check", empty, origin = origin, management = true)
        assertEquals(200, state.statusCode())
        assertEquals(JsonPrimitive(false), Json.parseToJsonElement(state.body()).jsonObject["supported"])
        assertEquals(409, f.request("$base/install", buildJsonObject { put("version", "v8.8.8") },
            origin = origin, management = true).statusCode())
    }

    @Test fun decisionsUseOnlyAnExplicitTavernOriginAndNeverBorrowChatCredentials(): Unit = test { fixture ->
        val path = "/v1beta/decisions"
        val origin = "http://localhost:8123"
        assertEquals(403, fixture.request(path, origin = origin, method = "OPTIONS").statusCode())
        fixture.runtime.saveMonitorPort(8123)
        val opts = fixture.request(path, origin = origin, method = "OPTIONS")
        assertEquals(204, opts.statusCode())
        assertEquals(origin, opts.headers().firstValue("Access-Control-Allow-Origin").orElse(""))
        assertEquals(401, fixture.request(path, buildJsonObject {}, origin = origin).statusCode())
        assertEquals(403, fixture.request("/__ggw/results", origin = origin).statusCode())
        fixture.runtime.saveMonitorPort(null)
        assertEquals(403, fixture.request(path, origin = origin, method = "OPTIONS").statusCode())
    }

    @Test fun monitorNeedsExplicitConsentIndependentOfLegacyReplayPort(): Unit = test { fixture ->
        val setting = "/__ggw/connection/monitor-port"
        val monitor = "/__ggw/tavern-monitor"
        val origin = "http://127.0.0.1:8123"
        val enable = buildJsonObject { put("port", 8123) }
        assertNull(fixture.runtime.monitorPort)
        assertEquals(403, fixture.request(monitor, origin = "http://localhost:8008").statusCode())
        assertEquals(404, fixture.request(setting, enable).statusCode())
        assertEquals(403, fixture.request(setting, enable, origin = origin, management = true).statusCode())
        for (port in listOf(0, -1, 65536, fixture.port))
            assertEquals(400, fixture.request(setting, buildJsonObject { put("port", port) }, management = true).statusCode())
        assertEquals(200, fixture.request(setting, enable, bearer = false, management = true).statusCode())
        assertEquals(8123, WindowsPreferencesStore(fixture.root).load().monitorPort)
        assertEquals(200, fixture.request(monitor, bearer = false, origin = origin).statusCode())
        assertEquals(403, fixture.request("/__ggw/results", origin = origin).statusCode())
        assertEquals(403, fixture.request(setting, enable, origin = origin, management = true).statusCode())
        assertEquals(200, fixture.request(setting, buildJsonObject { put("port", JsonNull) }, management = true).statusCode())
        assertNull(WindowsPreferencesStore(fixture.root).load().monitorPort)
        assertEquals(403, fixture.request(monitor, origin = origin).statusCode())
        assertEquals(8008, fixture.runtime.replayTavernPort)
    }

    @Test fun monitorIsReadOnlyBoundToTavernOriginAndContainsOnlyFiveSummaries(): Unit = test { fixture ->
        fixture.runtime.saveMonitorPort(8008)
        val path = "/__ggw/tavern-monitor"
        val origin = "http://127.0.0.1:8008"
        fun get() = fixture.request(path, bearer = false, origin = origin)
        assertEquals(403, fixture.request(path, bearer = false).statusCode())
        assertEquals(403, fixture.request(path, origin = "http://localhost:8009").statusCode())
        assertEquals(403, fixture.request(path, origin = "https://untrusted.invalid").statusCode())
        assertEquals(403, fixture.request(path, buildJsonObject {}, origin = origin).statusCode())
        assertEquals(400, fixture.request("$path?after=invalid", origin = origin, bearer = false).statusCode())
        assertEquals(401, fixture.request("/__ggw/results", origin = origin, bearer = false).statusCode())
        val empty = Json.parseToJsonElement(get().body())
        assertTrue(empty["recent"].items.isEmpty())
        val ids = (1..6).map { fixture.seed().first }
        val response = get()
        assertEquals(200, response.statusCode())
        assertEquals(origin, response.headers().firstValue("Access-Control-Allow-Origin").get())
        val data = Json.parseToJsonElement(response.body())
        assertNotEquals(empty["cursor"].text, data["cursor"].text)
        assertEquals(setOf("active", "requests", "recent", "cursor"), data.jsonObject.keys)
        assertEquals(5, data["recent"].items.size)
        assertTrue(data["recent"].items.all { it["httpStatus"].integer == 200 && it["complete"].boolean == true })
        assertTrue(data["recent"].items.all { row ->
            row["replayKey"].text?.matches(Regex("[0-9a-f]{64}")) == true &&
                row.jsonObject.keys.none { it in setOf("id","replay","resultId","deliveryId","request","native","rawArchives") }
        })
        for (value in ids + listOf(fixture.key, "synthetic", "warning", "account", "messages"))
            assertFalse(response.body().contains(value))
        fixture.store.clearAll()
        assertTrue(Json.parseToJsonElement(get().body())["recent"].items.isEmpty())
        fixture.runtime.saveMonitorPort(null)
        assertEquals(403, get().statusCode())
    }

    @Test fun tavernQuickReplayIsOriginBoundOneShotAndCannotReplaceAnotherSelection(): Unit = test { fixture ->
        fixture.runtime.saveMonitorPort(8008)
        val origin = "http://127.0.0.1:8008"
        fun monitor() = Json.parseToJsonElement(fixture.request("/__ggw/tavern-monitor", bearer = false, origin = origin).body())
        fun action(key: String, verb: String = "arm", site: String? = origin) = fixture.request("/__ggw/tavern-monitor/replay",
            buildJsonObject { put("action", verb); put("key", key) }, bearer = false, origin = site)
        val (id, request) = fixture.seed()
        val key = assertNotNull(monitor()["recent"][0]["replayKey"].text)
        assertEquals(403, action(key,site = null).statusCode())
        assertEquals(403, action(key,site = "http://localhost:8009").statusCode())
        assertEquals(409, action(id).statusCode())
        assertEquals(409, action(key, "partial").statusCode())
        val armed = action(key)
        assertEquals(200, armed.statusCode())
        assertFalse(armed.body().contains(id) || armed.body().contains("synthetic"))
        val waiting = monitor()
        assertEquals(true, waiting["recent"][0]["waitingReplay"].boolean)
        assertEquals(409, action(key).statusCode())
        val cancel = assertNotNull(waiting["pending"]["key"].text)
        assertEquals(200, action(cancel,"cancel").statusCode())
        assertNull(monitor()["pending"])
        assertEquals(409, action(key).statusCode())
        assertEquals(200, action(assertNotNull(monitor()["recent"][0]["replayKey"].text)).statusCode())
        assertEquals(409, action(cancel,"cancel").statusCode())
        val response = fixture.request("/v1/chat/completions", request)
        assertEquals(200, response.statusCode())
        assertEquals("true", response.headers().firstValue("X-GGW-Replay").orElse(""))
        assertTrue(response.body().contains("synthetic visible response"))
        assertNull(monitor()["pending"])
        assertFalse(Files.exists(fixture.root.resolve("signer-state")))
    }

    @Test fun tavernPartialActionRequiresTextAndExplicitSelection(): Unit = test { fixture ->
        fixture.runtime.saveMonitorPort(8008)
        val model = "gemini-4-carbon"
        val id = UUID.randomUUID().toString()
        val writer = fixture.store.begin(id, ApiProtocol.OPENAI, buildJsonObject { put("model", model) }, ModelSpec(model, CatalogModel(model)))
        writer.response("synthetic",model,1,200)
        writer.wrap(ByteArrayInputStream("synthetic body".toByteArray())).use { it.readBytes() }
        val chunk = GenerationChunk(parts = listOf(buildJsonObject { put("text","synthetic fragment") }))
        writer.chunk(chunk); writer.delivered(chunk)
        writer.finish(InvocationStatus.ERROR,503,"busy")
        val origin = "http://127.0.0.1:8008"
        val recent = Json.parseToJsonElement(fixture.request("/__ggw/tavern-monitor",bearer=false,origin=origin).body())["recent"][0]
        assertEquals(true,recent["partialReplayable"].boolean)
        fun submit(action: String) = fixture.request("/__ggw/tavern-monitor/replay",
            buildJsonObject { put("key",assertNotNull(recent["replayKey"].text)); put("action",action) },bearer=false,origin=origin)
        assertEquals(409,submit("arm").statusCode())
        val response = submit("partial")
        assertEquals(200,response.statusCode())
        assertFalse(response.body().contains("synthetic"))
        assertEquals(true,Json.parseToJsonElement(response.body())["pending"]["partial"].boolean)
        val replayed = fixture.request("/v1/chat/completions",buildJsonObject { put("model",model) })
        assertEquals("true",replayed.headers().firstValue("X-GGW-Replay-Partial").orElse(""))
        assertTrue(replayed.body().contains("synthetic fragment"))
    }

    @Test fun explicitStopIsScopedToOneRequestAndOneOrigin(): Unit = test { fixture ->
        fixture.runtime.saveMonitorPort(8008)
        kotlinx.coroutines.coroutineScope {
            val model = "gemini-4-carbon"
            val origin = "http://127.0.0.1:8008"
            fun startOne(id: String) = launch(kotlinx.coroutines.Dispatchers.IO) {
                val first = InvocationRecord(id = id, model = model, protocol = ApiProtocol.OPENAI, status = InvocationStatus.ACTIVE)
                fixture.hooks.begin(id,ApiProtocol.OPENAI,buildJsonObject { put("model",model) }, ModelSpec(model,CatalogModel(model)))
                fixture.runtime.records.publish(first)
                try { kotlinx.coroutines.awaitCancellation() }
                catch (cancel: ManualGenerationStop) {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                        fixture.hooks.finish(first.copy(status = InvocationStatus.CANCELLED),499,cancel.message)
                    }
                }
            }
            fun monitor() = Json.parseToJsonElement(fixture.request("/__ggw/tavern-monitor",bearer=false,origin=origin).body())
            val ids = List(2) { UUID.randomUUID().toString() }
            val jobs = ids.map { startOne(it) }
            kotlinx.coroutines.withTimeout(5000) { while (monitor()["requests"].items.size != 2) kotlinx.coroutines.delay(20) }
            val a = monitor()["requests"][0]
            val key = assertNotNull(a["stopKey"].text)
            assertFalse(ids.any { a.toString().contains(it) })
            val body = buildJsonObject { put("key",key) }
            val path = "/__ggw/tavern-monitor/stop"
            assertEquals(403,fixture.request(path,body,bearer=false).statusCode())
            assertEquals(403,fixture.request(path,body,bearer=false,origin="http://localhost:8009").statusCode())
            assertEquals(401,fixture.request("/__ggw/progress/stop",body,bearer=false,origin=origin,management=true).statusCode())
            assertEquals(200,fixture.request(path,body,bearer=false,origin=origin).statusCode())
            kotlinx.coroutines.withTimeout(5000) { while (monitor()["active"].integer != 1) kotlinx.coroutines.delay(20) }
            assertEquals(409,fixture.request(path,body,bearer=false,origin=origin).statusCode())
            val rest = monitor()["requests"].items.single()
            assertNotEquals(key,rest["stopKey"].text)
            val other = buildJsonObject { put("key",assertNotNull(rest["stopKey"].text)) }
            assertEquals(200,fixture.request("/__ggw/progress/stop",other,bearer=false,management=true).statusCode())
            kotlinx.coroutines.withTimeout(5000) { jobs.forEach { it.join() } }
            assertEquals(0,monitor()["active"].integer)
            assertEquals(2,monitor()["recent"].items.count { it["manualStop"].boolean == true })
        }
    }

    @Test fun progressRequiresTheLocalManagementPageAndRejectsMalformedCursors(): Unit = test { fixture ->
        val path = "/__ggw/progress"
        assertEquals(401, fixture.request(path, bearer = false).statusCode())
        assertEquals(404, fixture.request(path).statusCode())
        assertEquals(403, fixture.request(path, bearer = false, management = true, origin = "https://untrusted.invalid").statusCode())
        assertEquals(401, fixture.request(path, bearer = false, management = true, origin = "http://127.0.0.1:8008").statusCode())
        assertEquals(403, fixture.request(path, bearer = false, management = true,
            headers = mapOf("Sec-Fetch-Site" to "cross-site")).statusCode())
        for (cursor in listOf("invalid", "a".repeat(65))) {
            assertEquals(400, fixture.request("$path?after=$cursor", bearer = false, management = true).statusCode())
        }
        val ready = fixture.request(path, bearer = false, management = true)
        assertEquals(200, ready.statusCode())
        val data = Json.parseToJsonElement(ready.body())
        assertEquals(0, data["active"].integer)
        assertTrue(data["requests"].items.isEmpty())
        assertTrue(assertNotNull(data["cursor"].text).matches(Regex("[0-9a-f]{64}")))
        assertFalse(ready.body().contains(fixture.key))
    }

    @Test fun effortUsesFinalWireRatherThanRawLevelOrThoughtVisibility() {
        val model = CatalogModel("gemini-4-carbon", thinkingLevels = listOf("LOW", "MEDIUM", "HIGH"))
        fun effort(fields: String, suffix: String? = null, selected: CatalogModel = model): String {
            val request = Json.parseToJsonElement("""{"messages":[{"role":"user","content":"test"}],$fields}""").jsonObject
            val body = RequestConversion.gemini(ApiProtocol.OPENAI, request, ModelSpec(selected.name, selected, suffix), ThoughtSignatures())
            return windowsThinkingControl(WireEncoder.encode(body, selected.name))
        }
        assertEquals("DEFAULT", effort(""""include_thoughts":true"""))
        assertEquals("DEFAULT", effort(""""include_thoughts":false"""))
        assertEquals("HIGH", effort(""""reasoning_effort":"high""""))
        assertEquals("HIGH", effort(""""reasoning_effort":"xhigh""""))
        assertEquals("LOW", effort(""""reasoning_effort":"high"""", "LOW"))
        assertEquals("MEDIUM", effort(""""extra_body":{"google":{"thinking_config":{"thinking_level":"medium"}}}"""))
        assertEquals("XHIGH", effort(""""reasoning":{"effort":"xhigh"}""", selected = model.copy(thinkingLevels = listOf("HIGH","XHIGH"))))
        assertEquals("BUDGET:4096", effort(""""thinking_budget":4096"""))
        assertEquals("BUDGET:-1", effort(""""thinking_budget":-1"""))
        assertEquals("LOW", effort(""""thinking_budget":0"""))
        assertEquals("BUDGET:0", effort(""""thinking_budget":0""", selected = model.copy(thinkingLevels = emptyList())))
    }

    @Test fun responseStartSkipsUnacceptedAttempts() {
        val base = InvocationRecord(startedAt = 1000L)
        assertNull(base.responseDelay())
        fun attempt(at: Long, ok: Boolean) = QuotaAttempt("test", "model", startedAt = at, countedCall = ok)
        assertEquals(200L, base.copy(quotaAttempts = listOf(attempt(1100,false), attempt(1200,true), attempt(1900,true))).responseDelay())
    }

    @Test fun monitorDistinguishesThoughtsFromAnswerWithCumulativeUsage(): Unit = test { fixture ->
        fixture.runtime.saveMonitorPort(8008)
        val id = UUID.randomUUID().toString()
        val model = "gemini-4-argon"
        val context = fixture.hooks.begin(id, ApiProtocol.OPENAI, buildJsonObject { put("model", model) },
            ModelSpec(model, CatalogModel(model)))
        val observer = assertNotNull(context[WindowsGenerationObservation]).observer
        val first = InvocationRecord(id = id, model = model, protocol = ApiProtocol.OPENAI,
            delivery = Delivery.SSE.label, status = InvocationStatus.ACTIVE)
        fixture.runtime.records.publish(first)
        fun checkRow(phase: String, thoughts: Long) {
            val raw = fixture.request("/__ggw/tavern-monitor", bearer = false, origin = "http://localhost:8008").body()
            assertFalse(raw.contains("private-text") || raw.contains(id))
            val row = Json.parseToJsonElement(raw)["requests"].items.single()
            assertEquals("HIGH", row["thinkingControl"].text)
            assertEquals(phase, row["phase"].text)
            assertEquals(thoughts, row["thoughtTokens"].long)
        }
        observer.thinkingControl("HIGH")
        observer.chunk(GenerationChunk(usage = Usage(thoughts = 5)))
        checkRow("thinking", 5)
        val thought = buildJsonObject { put("thought", true); put("text", "private-text") }
        observer.chunk(GenerationChunk(parts = listOf(thought)))
        fixture.runtime.records.publish(first.copy(ttftMs = 80, thinkingTokens = 31))
        checkRow("thinking", 31)
        val answer = buildJsonObject { put("text", "private-text") }
        observer.chunk(GenerationChunk(parts = listOf(thought, answer), usage = Usage(thoughts = 38, output = 2)))
        checkRow("generating", 38)
        observer.chunk(GenerationChunk(usage = Usage(thoughts = 38)))
        checkRow("generating", 38)
        observer.delivered(GenerationChunk(usage = Usage(input = 99000, thoughts = 38, output = 2)))
        observer.continuing(2)
        checkRow("continuing", 38)
        val paused = Json.parseToJsonElement(fixture.request("/__ggw/tavern-monitor",
            bearer = false, origin = "http://localhost:8008").body())["requests"].items.single()
        assertEquals(2, paused["round"].integer)
        assertNotNull(paused["roundStart"].long)
        assertNull(paused["rateSamples"])
        observer.chunk(GenerationChunk(parts = listOf(answer)))
        checkRow("generating", 38)
        fixture.hooks.finish(first.copy(status = InvocationStatus.SUCCESS), 200, null)
        assertEquals("HIGH", fixture.store.page()["records"].items.single()["thinkingControl"].text)
        assertEquals("HIGH", fixture.store.recentMeasurements().single()["thinkingControl"].text)
    }

    @Test fun progressWakesForMeasuredPhasesAndArchivesWithoutExposingContent(): Unit = test { fixture ->
        fixture.runtime.saveMonitorPort(8008)
        fun progress(): JsonElement {
            val response = fixture.request("/__ggw/progress", bearer = false, management = true)
            assertEquals(200, response.statusCode(), response.body())
            return Json.parseToJsonElement(response.body())
        }
        fun pending(cursor: String) = fixture.client.sendAsync(
            HttpRequest.newBuilder(URI("http://127.0.0.1:${fixture.port}/__ggw/progress?after=$cursor"))
                .header("X-GGW-Management", "1").GET().build(), HttpResponse.BodyHandlers.ofString())
        fun assertNoPrivateFields(value: JsonElement) {
            val raw = value.toString()
            for (privateValue in listOf("synthetic-private-prompt", "synthetic-private-response",
                "synthetic-private-account", "synthetic-private-error", "synthetic-private-tool", fixture.key)) {
                assertFalse(raw.contains(privateValue), "Progress must contain measurements only")
            }
        }
        val initial = progress()
        val id = UUID.randomUUID().toString()
        val request = buildJsonObject { put("model", "gemini-4-argon"); put("prompt", "synthetic-private-prompt") }
        val context = fixture.hooks.begin(id, ApiProtocol.OPENAI, request, ModelSpec("gemini-4-argon", CatalogModel("gemini-4-argon")))
        val observer = assertNotNull(context[WindowsGenerationObservation]).observer
        val first = InvocationRecord(id = id, model = "gemini-4-argon", protocol = ApiProtocol.OPENAI,
            delivery = Delivery.SSE.label, status = InvocationStatus.ACTIVE, accountLabel = "synthetic-private-account",
            error = "synthetic-private-error", tools = listOf("synthetic-private-tool"),
            events = listOf(InvocationEvent(0, "synthetic-private-error", "synthetic-private-prompt")))
        fixture.runtime.records.publish(first)
        val waiting = progress()
        assertNotEquals(initial["cursor"].text, waiting["cursor"].text)
        assertEquals("waiting", waiting["requests"].items.single()["phase"].text)
        assertNull(waiting["requests"].items.single()["tokensPerSecond"])
        assertNoPrivateFields(waiting)

        val parked = pending(assertNotNull(waiting["cursor"].text))
        assertFailsWith<TimeoutException> { parked.get(100, TimeUnit.MILLISECONDS) }
        val generating = first.copy(ttftMs = 300, outputTokens = 20, thinkingTokens = 7, totalTokens = 127,
            generationStartMs = 400, generationStartTokens = 10, generationEndMs = 1_400)
        fixture.runtime.records.publish(generating)
        val wake = parked.get(5, TimeUnit.SECONDS)
        assertEquals(200, wake.statusCode())
        val active = Json.parseToJsonElement(wake.body())
        val row = active["requests"].items.single()
        assertEquals("generating", row["phase"].text)
        assertEquals(300L, row["firstOutputMs"].long)
        assertEquals(127L, row["totalTokens"].long)
        assertEquals(7L, row["thoughtTokens"].long)
        assertEquals(27L, row["generatedTokens"].long)
        assertEquals(first.startedAt + 300, row["averageStart"].long)
        assertEquals(first.startedAt + 1400, row["lastGrowth"].long)
        assertNoPrivateFields(active)
        val monitor = Json.parseToJsonElement(fixture.request("/__ggw/tavern-monitor",
            bearer = false, origin = "http://localhost:8008").body())
        assertNoPrivateFields(monitor)
        assertFalse(monitor.toString().contains(id))
        assertEquals(1, monitor["active"].integer)
        assertEquals("generating", monitor["requests"].items.single()["phase"].text)
        assertEquals(27L, monitor["requests"].items.single()["generatedTokens"].long)

        val completed = generating.copy(status = InvocationStatus.SUCCESS, durationMs = 5_000)
        fixture.runtime.records.publish(completed)
        val saving = progress()
        assertEquals("saving", saving["requests"].items.single()["phase"].text)
        assertNoPrivateFields(saving)
        observer.wrap(ByteArrayInputStream("synthetic-private-response".toByteArray())).use { it.readBytes() }
        val chunk = GenerationChunk(parts = listOf(buildJsonObject { put("text", "synthetic-private-response") }),
            finish = "STOP", usage = Usage(input = 100, output = 20, thoughts = 7, total = 127))
        observer.chunk(chunk); observer.delivered(chunk)
        val finishing = pending(assertNotNull(saving["cursor"].text))
        fixture.hooks.finish(completed, 200, null)
        finishing.get(5, TimeUnit.SECONDS)
        val ended = progress()
        val finishedMonitor = Json.parseToJsonElement(fixture.request("/__ggw/tavern-monitor",
            bearer = false, origin = "http://localhost:8008").body())
        assertNoPrivateFields(finishedMonitor)
        assertEquals(0, finishedMonitor["active"].integer)
        assertEquals(5_000L, finishedMonitor["recent"].items.single()["durationMs"].long)
        val recent = finishedMonitor["recent"].items.single()
        assertEquals(127L, recent["totalTokens"].long)
        assertEquals(20L, recent["outputTokens"].long)
        assertEquals(7L, recent["thoughtTokens"].long)
        assertNull(recent["inputTokens"])
        assertEquals(0, ended["active"].integer)
        assertTrue(ended["requests"].items.isEmpty())
        assertNotEquals(initial["recordsVersion"].text, ended["recordsVersion"].text)
        val saved = fixture.store.page()["records"].items.single()
        assertEquals(5_000L, saved["durationMs"].long)
        assertEquals(300L, saved["firstOutputMs"].long)
        assertEquals(0, saved["thoughtChars"].integer)
        assertEquals(7L, saved["thoughtTokens"].long)
        assertEquals(27000.0 / 4700, saved["tokensPerSecond"]!!.jsonPrimitive.double)

        // A completed archive also wakes an idle watcher, without any model work.
        val idle = pending(assertNotNull(ended["cursor"].text))
        assertFailsWith<TimeoutException> { idle.get(100, TimeUnit.MILLISECONDS) }
        fixture.seed()
        val archived = Json.parseToJsonElement(idle.get(5, TimeUnit.SECONDS).body())
        assertNotEquals(ended["recordsVersion"].text, archived["recordsVersion"].text)
        assertEquals(0, archived["active"].integer)
        assertTrue(archived["requests"].items.isEmpty())
        assertFalse(Files.exists(fixture.root.resolve("signer-state")))
    }


    @Test fun localKeyChangesTakeEffectImmediatelyAndPersist(): Unit = test { fixture ->
        fun setKey(key: String) = fixture.request("/__ggw/connection/key", buildJsonObject { put("apiKey", key) },
            bearer = false, management = true)
        fun connection() = Json.parseToJsonElement(fixture.request("/__ggw/connection", bearer = false, management = true).body())
        fun persistedKey() = WindowsPreferencesStore(fixture.root).load().gateway.config.apiKey
        val modelPaths = listOf("/v1/models", "/v1beta/models")
        assertEquals(fixture.key, connection()["apiKey"].text)
        assertEquals(true, connection()["keyRequired"].boolean)
        for (path in modelPaths) {
            assertEquals(200, fixture.request(path).statusCode())
            assertEquals(401, fixture.request(path, bearer = false).statusCode())
        }

        val cleared = setKey(" \t ")
        assertEquals(200, cleared.statusCode(), cleared.body())
        assertEquals(buildJsonObject { put("saved", true); put("keyRequired", false) }, Json.parseToJsonElement(cleared.body()))
        assertEquals("", persistedKey())
        assertEquals("", connection()["apiKey"].text)
        assertEquals(false, connection()["keyRequired"].boolean)
        for (path in modelPaths) {
            assertEquals(200, fixture.request(path, bearer = false).statusCode())
            assertEquals(200, fixture.request(path, bearer = false, headers = mapOf("Authorization" to "Bearer ignored-fixture-key")).statusCode())
        }
        assertEquals(200, fixture.request("/v1beta/models?key=ignored-fixture-query", bearer = false).statusCode())
        for (path in listOf("/__ggw/status", "/__ggw/results", "/__ggw/connection")) {
            assertEquals(401, fixture.request(path).statusCode())
        }
        for (path in listOf("/__ggw/replay/prepare", "/__ggw/replay")) {
            assertEquals(401, fixture.request(path, buildJsonObject {}).statusCode())
        }
        assertEquals(200, fixture.request("/__ggw/results", bearer = false, management = true).statusCode())

        val updatedKey = "synthetic-replacement-key"
        val updated = setKey(" $updatedKey ")
        assertEquals(200, updated.statusCode(), updated.body())
        assertEquals(buildJsonObject { put("saved", true); put("keyRequired", true) }, Json.parseToJsonElement(updated.body()))
        assertEquals(updatedKey, persistedKey())
        assertEquals(updatedKey, connection()["apiKey"].text)
        for (path in modelPaths) {
            assertEquals(401, fixture.request(path).statusCode())
            assertEquals(401, fixture.request(path, bearer = false).statusCode())
        }
        assertEquals(200, fixture.request("/v1/models", bearer = false, headers = mapOf("Authorization" to "Bearer $updatedKey")).statusCode())
        assertEquals(200, fixture.request("/v1beta/models", bearer = false, headers = mapOf("x-goog-api-key" to updatedKey)).statusCode())
    }

    @Test fun keyUpdatesRequireLocalManagementAndAValidJsonString(): Unit = test { fixture ->
        val path = "/__ggw/connection/key"
        val change = buildJsonObject { put("apiKey", "synthetic-new-key") }
        assertEquals(404, fixture.request(path, change).statusCode())
        assertEquals(401, fixture.request(path, change, bearer = false, management = true, origin = "http://127.0.0.1:8008").statusCode())
        assertEquals(403, fixture.request(path, change, bearer = false, management = true, origin = "https://untrusted.invalid").statusCode())
        assertEquals(401, fixture.request(path, change, bearer = false, management = true, origin = "http://127.0.0.1:${fixture.port}",
            headers = mapOf("Sec-Fetch-Site" to "cross-site")).statusCode())
        val invalid = listOf(
            buildJsonObject {},
            buildJsonObject { put("apiKey", JsonNull) },
            buildJsonObject { put("apiKey", 123) },
            buildJsonObject { put("apiKey", buildJsonObject {}) },
            buildJsonObject { put("apiKey", "中文") },
            buildJsonObject { put("apiKey", "key with space") },
            buildJsonObject { put("apiKey", "key\r\nvalue") },
            buildJsonObject { put("apiKey", "x".repeat(1025)) },
        )
        for (value in invalid) {
            assertEquals(400, fixture.request(path, value, bearer = false, management = true).statusCode())
        }
        assertEquals(fixture.key, fixture.runtime.state.snapshot.config.apiKey)
        assertEquals(fixture.key, WindowsPreferencesStore(fixture.root).load().gateway.config.apiKey)
    }

    @Test fun blankKeyRejectsCrossOriginAndTunneledApiRequests(): Unit = test { fixture ->
        val cleared = fixture.request("/__ggw/connection/key", buildJsonObject { put("apiKey", "") }, bearer = false, management = true)
        assertEquals(200, cleared.statusCode())
        val path = "/v1/models"
        val ownOrigin = "http://127.0.0.1:${fixture.port}"
        assertEquals(200, fixture.request(path, bearer = false, origin = ownOrigin,
            headers = mapOf("Sec-Fetch-Site" to "same-origin")).statusCode())
        for (origin in listOf("https://untrusted.invalid", "null", "http://127.0.0.1:8008")) {
            for (method in listOf("GET", "OPTIONS")) {
                val denied = fixture.request(path, bearer = false, origin = origin, method = method)
                assertEquals(403, denied.statusCode())
                assertTrue(denied.headers().firstValue("Access-Control-Allow-Origin").isEmpty)
            }
        }
        assertEquals(403, fixture.request(path, bearer = false, origin = ownOrigin,
            headers = mapOf("Sec-Fetch-Site" to "cross-site")).statusCode())
        assertEquals(403, fixture.request(path, bearer = false,
            headers = mapOf(LocalGateway.TUNNEL_ORIGIN_HEADER to "synthetic-tunnel-marker")).statusCode())
    }

    @Test fun exactTicketReplaysNativeReasoningAndToolsOnceWithoutAnySignerOrInvocation(): Unit = test { fixture ->
        val (id, request) = fixture.seed()
        val operation = fixture.operation(id, request)
        val prepared = fixture.request("/__ggw/replay/prepare", operation)
        assertEquals(200, prepared.statusCode(), prepared.body())
        val ticket = Json.parseToJsonElement(prepared.body())["ticket"]!!
        val claim = JsonObject(operation + ("ticket" to ticket))
        val wrong = JsonObject(claim + ("scope" to JsonObject(claim["scope"]!!.jsonObject + ("chatId" to JsonPrimitive("different-chat")))))
        assertEquals(409, fixture.request("/__ggw/replay", wrong).statusCode())
        val result = fixture.request("/__ggw/replay", claim)
        assertEquals(200, result.statusCode(), result.body())
        val choice = Json.parseToJsonElement(result.body())["choices"].items.single()
        assertEquals(0, choice["index"].integer)
        assertEquals("synthetic visible response", choice["message"]["content"].text)
        assertEquals("synthetic native reasoning", choice["message"]["reasoning_content"].text)
        assertEquals("synthetic-call", choice["message"]["tool_calls"].items.single()["id"].text)
        assertEquals(0L, Json.parseToJsonElement(result.body())["usage"]["total_tokens"].long)
        assertEquals(409, fixture.request("/__ggw/replay", claim).statusCode())
        assertTrue(fixture.runtime.records.recent(200).isEmpty())
        assertFalse(Files.exists(fixture.root.resolve("signer-state")))
    }

    @Test fun streamingReplayUsesDeltaToolFramesAndDoneWithExactRequestBinding(): Unit = test { fixture ->
        val (id, original) = fixture.seed()
        val streaming = JsonObject(original + ("stream" to JsonPrimitive(true)))
        val operation = fixture.operation(id, streaming)
        val prepare = fixture.request("/__ggw/replay/prepare", operation)
        assertEquals(200, prepare.statusCode(), prepare.body())
        val claim = JsonObject(operation + ("ticket" to Json.parseToJsonElement(prepare.body())["ticket"]!!))
        val result = fixture.request("/__ggw/replay", claim)
        assertEquals(200, result.statusCode(), result.body())
        assertTrue(result.body().endsWith("data: [DONE]\n\n"))
        val frames = result.body().lineSequence().filter { it.startsWith("data: {") }.map { Json.parseToJsonElement(it.removePrefix("data: ")) }.toList()
        assertTrue(frames.any { frame -> frame["choices"].items.any { it["delta"]["reasoning_content"].text == "synthetic native reasoning" } })
        assertTrue(frames.any { frame -> frame["choices"].items.any { choice -> choice["delta"]["tool_calls"].items.any { it["index"].integer == 0 && it["function"]["name"].text == "synthetic_tool" } } })
        assertTrue(frames.any { it["usage"]["total_tokens"].long == 0L })
        assertTrue(fixture.runtime.records.recent(200).isEmpty())
    }

    @Test fun missingOrIncompatibleOldResultsFailLocallyAndExportPreservesRaw(): Unit = test { fixture ->
        val (id, request) = fixture.seed()
        val incompatible = JsonObject(request - "tools")
        assertEquals(409, fixture.request("/__ggw/replay/prepare", fixture.operation(id, incompatible)).statusCode())
        assertEquals(404, fixture.request("/__ggw/replay/prepare", fixture.operation(UUID.randomUUID().toString(), request)).statusCode())
        val exported = fixture.request("/__ggw/results/$id/export")
        assertEquals(200, exported.statusCode())
        assertTrue(exported.body().contains("synthetic-tool-proof"))
        assertTrue(exported.body().contains("synthetic complete raw response"))
        assertFalse(Files.exists(fixture.root.resolve("signer-state")))
    }

    @Test fun modelSyncRequiresManagementAndReportsEmptyAccounts(): Unit = test { fixture ->
        val path = "/__ggw/models/refresh"
        assertEquals(404, fixture.request(path, method = "POST").statusCode())
        assertEquals(404, fixture.request(path, management = true).statusCode())
        val reply = fixture.request(path, bearer = false, management = true, method = "POST")
        assertEquals(200, reply.statusCode())
        val data = Json.parseToJsonElement(reply.body())
        assertEquals(false, data["refreshOk"].boolean)
        assertEquals(true, data["usesDefaults"].boolean)
        assertFalse(reply.body().contains("gemini-4-argon"))
    }

    @Test fun modelSelectionRejectsMalformedInputAndFiltersBothModelLists(): Unit = test { fixture ->
        val selected = buildJsonObject { put("selected", buildJsonArray { add("pg-gemini-4-hydrogen"); add("假流式-gemini-4-hydrogen") }) }
        assertEquals(200, fixture.request("/__ggw/models", selected, bearer = false, management = true).statusCode())
        for (invalid in listOf(buildJsonObject {}, buildJsonObject { put("selected", JsonNull) },
            buildJsonObject { put("selected", "pg-gemini-4-hydrogen") },
            buildJsonObject { put("selected", buildJsonArray { add(123) }) })) {
            assertEquals(400, fixture.request("/__ggw/models", invalid, bearer = false, management = true).statusCode())
        }
        val openai = Json.parseToJsonElement(fixture.request("/v1/models").body())
        assertEquals(listOf("假流式-gemini-4-hydrogen", "gemini-4-hydrogen"), openai["data"].items.map { it["id"].text })
        val gemini = Json.parseToJsonElement(fixture.request("/v1beta/models").body())
        assertEquals(listOf("models/假流式-gemini-4-hydrogen", "models/gemini-4-hydrogen"),
            gemini["models"].items.map { it["name"].text })
        assertEquals(404, fixture.request("/__ggw/models", selected, management = false).statusCode())
        assertEquals(200, fixture.request("/__ggw/models", bearer = false, management = true).statusCode())
    }

    @Test fun modelFilterGroupsActualBaseModelsBeforePaginationAndKeepsFullCounts(): Unit = test { fixture ->
        val helium = "gemini-helium"
        val neon = "gemini-4-neon"
        val heliumIds = (1..12).map {
            fixture.seed(helium, if (it % 2 == 0) "假流式-$helium-high" else "pg-$helium").first
        }.toSet()
        repeat(11) { fixture.seed(neon) }
        fixture.seed() // Retired models must still be selectable.
        fun page(number: Int, vararg names: String): JsonElement {
            val path = "/__ggw/results?page=$number" + names.joinToString("") { "&model=$it" }
            val reply = fixture.request(path, bearer = false, management = true)
            assertEquals(200, reply.statusCode())
            assertFalse(reply.body().contains("synthetic message"))
            return Json.parseToJsonElement(reply.body())
        }
        val first = page(1, helium)
        assertEquals(12, first["total"].integer)
        assertEquals(24, first["totalAll"].integer)
        assertEquals(2, first["totalPages"].integer)
        assertEquals(11, first["modelCounts"][neon].integer)
        assertEquals(1, first["modelCounts"]["gemini-4-argon"].integer)
        val second = page(2, helium)
        assertEquals(2, second["records"].items.size)
        assertEquals(heliumIds, (first["records"].items + second["records"].items).map { it["id"].text }.toSet())
        assertEquals(23, page(1, neon, helium)["total"].integer)
        assertEquals(24, page(1)["total"].integer)
        assertEquals(0, page(1, "absent")["total"].integer)
        fixture.seed(helium)
        assertEquals(13, page(1, helium)["total"].integer)
        fixture.store.clearAll()
        assertTrue(assertNotNull(page(1)["modelCounts"]).jsonObject.isEmpty())
    }

    @Test fun paginatedRowsClearImmediatelyAndMatchingReplayFailsLocally(): Unit = test { fixture ->
        fun status() = Json.parseToJsonElement(fixture.request("/__ggw/status", bearer = false, management = true).body())
        val emptyVersion = assertNotNull(status()["recordsVersion"].text)
        val seeded = (1..23).map { fixture.seed() }
        val populatedVersion = assertNotNull(status()["recordsVersion"].text)
        assertNotEquals(emptyVersion, populatedVersion)
        val (first, matchingRequest) = seeded.first()
        val legacy = Json.parseToJsonElement(fixture.request("/__ggw/results").body())
        assertEquals(23, legacy.jsonArray.size)
        for ((page, expected) in listOf(1 to 10, 2 to 10, 3 to 3)) {
            val response = fixture.request("/__ggw/results?page=$page", bearer = false, management = true)
            assertEquals(200, response.statusCode())
            val payload = Json.parseToJsonElement(response.body())
            assertEquals(expected, payload["records"].items.size)
            assertEquals(23, payload["total"].integer)
            assertEquals(200_000_000L, payload["maxStorageBytes"].long)
            assertEquals(populatedVersion, payload["version"].text)
        }
        assertEquals(400, fixture.request("/__ggw/results?page=0", bearer = false, management = true).statusCode())
        val armed = fixture.request("/__ggw/replay/arm", buildJsonObject { put("resultId", first) }, bearer = false, management = true)
        assertEquals(200, armed.statusCode(), armed.body())
        val clear = fixture.request("/__ggw/results/clear", buildJsonObject {}, bearer = false, management = true)
        assertEquals(200, clear.statusCode(), clear.body())
        assertEquals(23, Json.parseToJsonElement(clear.body())["cleared"].integer)
        assertEquals(404, fixture.request("/__ggw/results/$first").statusCode())
        assertEquals(404, fixture.request("/__ggw/results/$first/export").statusCode())
        val clearedVersion = assertNotNull(status()["recordsVersion"].text)
        assertNotEquals(populatedVersion, clearedVersion)
        fun replayState() = status()["replay"]["state"].text
        assertEquals("armed", replayState())
        val missed = fixture.request("/v1/chat/completions", matchingRequest)
        assertEquals(404, missed.statusCode(), missed.body())
        assertTrue(missed.body().contains("已清空或删除"))
        assertEquals("idle", replayState())
        val afterClear = Json.parseToJsonElement(fixture.request("/__ggw/results?page=1").body())
        assertEquals(0, afterClear["total"].integer)
        assertEquals(clearedVersion, afterClear["version"].text)
        assertTrue(Files.isDirectory(fixture.root.resolve("results").resolve(first)))
        assertFalse(Files.exists(fixture.root.resolve("signer-state")))
    }

    @Test fun clearCooldownIsLocalScopedAndCannotEraseANewerLimitOrVerification(): Unit {
        val until = System.currentTimeMillis() + 120_000
        val account = Account(id = "local-throttle", signedIn = true, verification = "private-test-challenge",
            cooldowns = mapOf("gemini-4-carbon" to Cooldown(until, "请求过快 (HTTP 429)"),
                "other" to Cooldown(until + 5000, "HTTP 503"), "expired" to Cooldown(1, "obsolete")),
            storedCookies = listOf(CookieSeed("SAPISID", "synthetic-cookie", ".google.com")))
        test(account) { fixture ->
            val path = "/__ggw/accounts/${account.id}/clear-cooldown"
            fun body(deadline: Long) = buildJsonObject { put("model", "gemini-4-carbon"); put("until", deadline) }
            fun status() = Json.parseToJsonElement(fixture.request("/__ggw/status", bearer = false, management = true)
                .body())["accounts"].items.single()
            val before = status()
            assertEquals(true, before["verificationRequired"].boolean)
            assertEquals(false, before["available"].boolean)
            assertFalse(before.toString().contains("private-test-challenge"))
            assertEquals(2, before["cooldowns"].items.size)
            assertTrue(before["cooldowns"].toString().contains("HTTP 429"))
            assertEquals(404, fixture.request(path, body(until)).statusCode())
            assertEquals(403, fixture.request(path, body(until), origin = "https://untrusted.invalid", management = true).statusCode())
            assertEquals(409, fixture.request(path, body(until - 1), bearer = false, management = true).statusCode())
            assertEquals(2, status()["cooldowns"].items.size)
            assertEquals(200, fixture.request(path, body(until), bearer = false, management = true).statusCode())
            assertEquals("other", status()["cooldowns"].items.single()["model"].text)
            assertEquals(true, status()["verificationRequired"].boolean)
            val saved = WindowsPreferencesStore(fixture.root).load().gateway.accounts.single()
            assertEquals(account.verification, saved.verification)
            assertEquals(account.storedCookies, saved.storedCookies)
            assertNull(saved.cooldown("gemini-4-carbon"))
            assertEquals(account.cooldown("other"), saved.cooldown("other"))
            assertFalse(Files.exists(fixture.root.resolve("signer-state")))
        }
    }

    @Test fun onlyExplicitConfirmationAndSuccessfulRefreshReadmitTheVerifiedAccount(): Unit {
        var pageNeedsVerification = true
        var directoryOk = true
        val account = Account(id = "pending-verification", signedIn = true,
            cooldowns = mapOf("other" to Cooldown(System.currentTimeMillis() + 120_000, "HTTP 429")),
            storedCookies = listOf(CookieSeed("SAPISID", "synthetic-cookie", ".google.com")))
        test(account, metadata = { index, _, _ ->
            if (pageNeedsVerification) throw WaaFailure.VerificationRequired("synthetic-cookie")
            WaaPageMetadata("synthetic-key", "synthetic@example.invalid", index, Playground.chatUrl(index))
        }, directory = { _, _ -> directoryOk }) { fixture ->
            fun refresh(query: String = "") = fixture.request("/__ggw/accounts/${account.id}/refresh$query",
                buildJsonObject {}, bearer = false, management = true)
            fun saved() = WindowsPreferencesStore(fixture.root).load().gateway.accounts.single()
            assertEquals(403, refresh().statusCode())
            assertFalse(saved().available)
            assertFalse(saved().verification.orEmpty().contains("synthetic-cookie"))
            pageNeedsVerification = false
            val ordinary = refresh()
            assertEquals(200, ordinary.statusCode())
            assertEquals(true, Json.parseToJsonElement(ordinary.body())["verificationRequired"].boolean)
            assertFalse(saved().available)
            directoryOk = false
            assertEquals(502, refresh("?verified=1").statusCode())
            assertFalse(saved().available)
            directoryOk = true
            assertEquals(200, refresh("?verified=1").statusCode())
            assertTrue(saved().available)
            assertEquals(account.cooldowns, saved().cooldowns)
            assertFalse(Files.exists(fixture.root.resolve("signer-state")))
        }
    }

    @Test fun managementCanPauseAndResumeAnAccountWithoutReplacingTheLogin(): Unit {
        val account = Account(id = "synthetic-pausable", revision = "synthetic-pause-revision", signedIn = true, enabled = false,
            cooldowns = mapOf("gemini-4-hydrogen" to Cooldown(System.currentTimeMillis() + 60_000, "synthetic throttle")),
            storedCookies = listOf(CookieSeed("SAPISID", "synthetic-only", ".google.com")))
        test(account) { fixture ->
            val path = "/__ggw/accounts/${account.id}/enabled"
            fun change(enabled: Boolean) = fixture.request(path, buildJsonObject { put("enabled", enabled) },
                bearer = false, management = true)
            fun enabledOnStatus() = Json.parseToJsonElement(fixture.request("/__ggw/status", bearer = false, management = true)
                .body())["accounts"].items.single()["enabled"].boolean
            assertEquals(404, fixture.request(path, buildJsonObject { put("enabled", true) }).statusCode())
            assertEquals(400, fixture.request(path, buildJsonObject { put("enabled", "true") }, bearer = false, management = true).statusCode())
            assertEquals(false, enabledOnStatus())
            assertEquals(200, change(true).statusCode())
            assertEquals(true, enabledOnStatus())
            assertEquals(true, WindowsPreferencesStore(fixture.root).load().gateway.accounts.single().enabled)
            assertEquals(200, change(false).statusCode())
            assertEquals(false, enabledOnStatus())
            val saved = WindowsPreferencesStore(fixture.root).load()
            assertEquals(account, saved.gateway.accounts.single())
            assertEquals(account.revision, saved.materials.single().revision)
            assertTrue(fixture.runtime.signer.supportsAccount(account))
            assertFalse(Files.exists(fixture.root.resolve("signer-state")))
        }
    }

    @Test fun onlyManagementCanRevealOrDeleteTheSyntheticAccount(): Unit {
        val account = Account(id = "synthetic-http-account", revision = "synthetic-http-revision", signedIn = true, enabled = false,
            email = "synthetic-http@example.invalid", storedCookies = listOf(CookieSeed("SAPISID", "synthetic-only", ".google.com")))
        test(account) { fixture ->
            val status = fixture.request("/__ggw/status", bearer = false, management = true)
            assertFalse(status.body().contains(account.email))
            assertEquals(404, fixture.request("/__ggw/accounts/${account.id}/email").statusCode())
            val email = fixture.request("/__ggw/accounts/${account.id}/email", bearer = false, management = true)
            assertEquals(200, email.statusCode())
            assertEquals(account.email, Json.parseToJsonElement(email.body())["email"].text)
            assertEquals(404, fixture.request("/__ggw/accounts/${account.id}/delete", buildJsonObject {}).statusCode())
            assertNotNull(fixture.runtime.state.account(account.id))
            val deleted = fixture.request("/__ggw/accounts/${account.id}/delete", buildJsonObject {}, bearer = false, management = true)
            assertEquals(200, deleted.statusCode(), deleted.body())
            assertNull(fixture.runtime.state.account(account.id))
            assertTrue(WindowsPreferencesStore(fixture.root).load().materials.isEmpty())
        }
    }
}
