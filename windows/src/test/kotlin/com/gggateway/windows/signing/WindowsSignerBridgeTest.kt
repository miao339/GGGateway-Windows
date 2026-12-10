package com.gggateway.windows.signing

import com.gggateway.gateway.Account
import com.gggateway.gateway.CookieSeed
import com.gggateway.gateway.Playground
import com.gggateway.gateway.SessionMaterial
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WindowsSignerBridgeTest {
    private val account = Account(id = "synthetic-account", revision = "revision-1")
    private val digest = "a".repeat(64)

    private fun snapshot(revision: String = account.revision, expires: Long = 1_000) = WindowsSignerSession(
        account.id, revision, expires, "synthetic=signer-only",
        SessionMaterial("synthetic=upstream", "synthetic=studio", 0, "synthetic-agent", "synthetic-site-key"),
    )

    private inner class Materials : WindowsSessionMaterialProvider {
        var current = snapshot()
        var acceptedHeaders: Map<String, String>? = null
        var writes = 0
        var offlineRequested = false
        override fun supportsAccount(account: Account): Boolean = current.accountId == account.id && current.revision == account.revision
        override fun isEditing(accountId: String): Boolean = false
        override suspend fun snapshot(accountId: String, allowOffline: Boolean): WindowsSignerSession {
            assertEquals(account.id, accountId)
            offlineRequested = allowOffline
            return current
        }
        override suspend fun afterSigning(accountId: String, expectedRevision: String, headers: Map<String, String>): WindowsSignerSession {
            if (current.revision != expectedRevision) throw WindowsSignerSessionException("Synthetic revision changed")
            acceptedHeaders = headers
            writes++
            current = WindowsSignerSession(current.accountId, current.revision, current.expiresAtEpochMillis,
                current.signerCookies, current.material.copy(userAgent = headers["User-Agent"] ?: current.material.userAgent))
            return current
        }
        override suspend fun acceptCookies(accountId: String, expectedRevision: String, url: String, headers: List<String>, allowOffline: Boolean) {
            if (current.revision != expectedRevision) throw WindowsSignerSessionException("Synthetic revision changed")
            writes++
        }
    }

    private class Channel(val handler: suspend (JsonObject) -> JsonObject) : WindowsSignerChannel {
        private val nextId = AtomicLong()
        val requests = mutableListOf<JsonObject>()
        val abandoned = mutableListOf<Long>()
        override fun nextRequestId(): Long = nextId.incrementAndGet()
        override suspend fun exchange(request: JsonObject): JsonObject {
            requests += request
            return handler(request)
        }
        override fun abandon(requestId: Long) { abandoned += requestId }
    }

    private fun response(request: JsonObject, id: Long = request["id"]!!.jsonPrimitive.long) = buildJsonObject {
        put("id", id)
        put("ok", true)
        put("proof", "!synthetic-proof-not-valid-for-network")
        put("digest", request["params"]!!.jsonObject["digest"]!!)
        put("headers", buildJsonObject { put("User-Agent", "synthetic-returned-agent") })
    }

    private suspend fun signing(bridge: WindowsSignerBridge, model: String = "synthetic-model") =
        withContext(WindowsSigningScope(account.id, account.revision, model)) {
            bridge.sign(account, digest, true, "synthetic prompt sample")
        }

    @Test fun firstMaterialDoesNotMintAndHonorsOfflineFlag() = runBlocking {
        val materials = Materials()
        val channel = Channel { error("material must not sign") }
        val bridge = WindowsSignerBridge(channel, materials, nowMillis = { 0 })
        assertEquals("synthetic-agent", bridge.material(account, true).userAgent)
        assertTrue(materials.offlineRequested)
        assertTrue(channel.requests.isEmpty())
        assertEquals(0, materials.writes)
        assertFalse(materials.current.toString().contains("signer-only"))
    }

    @Test fun accountSupportAndEditingAreDelegatedToCurrentMaterial() {
        val store = WindowsSessionMaterialStore { 0 }
        val channel = Channel { error("status queries must not sign") }
        val bridge = WindowsSignerBridge(channel, store, nowMillis = { 0 })
        assertFalse(bridge.supportsAccount(account))
        store.register(account, 1_000, listOf(com.gggateway.gateway.CookieSeed("SAPISID", "invented", ".google.com")),
            "invented-agent", "invented-api-key")
        assertTrue(bridge.supportsAccount(account))
        assertFalse(bridge.supportsAccount(account.copy(revision = "stale")))
        assertFalse(bridge.isEditing(account.id))
        store.setStatus(account.id, account.revision, editing = true)
        assertTrue(bridge.isEditing(account.id))
        store.setStatus(account.id, account.revision, supported = false)
        assertFalse(bridge.supportsAccount(account))
        assertTrue(channel.requests.isEmpty())
    }

    @Test fun mintUsesGoFieldsAndReturnsProviderMergedSession() = runBlocking {
        val materials = Materials()
        val channel = Channel { response(it) }
        val result = signing(WindowsSignerBridge(channel, materials, nowMillis = { 0 }))
        val request = channel.requests.single()
        val params = request["params"]!!.jsonObject
        assertEquals(JsonPrimitive("proof.mint"), request["method"])
        assertEquals(JsonPrimitive(digest), params["digest"])
        assertEquals(JsonPrimitive("synthetic-model"), params["model"])
        assertEquals(JsonPrimitive("synthetic prompt sample"), params["pagePrompt"])
        assertEquals(JsonPrimitive(true), params["forceRecreate"])
        assertEquals(JsonPrimitive(0), params["authUser"])
        assertEquals(JsonPrimitive("synthetic=signer-only"), params["cookies"])
        assertEquals("synthetic-returned-agent", result.session.userAgent)
        assertEquals(1, materials.writes)
        assertTrue(channel.abandoned.isEmpty())
    }


    @Test fun echoOfCookieSentBeforeRotationCannotReplaceTheNewSession() = runBlocking {
        val materials = Materials()
        val channel = Channel { request ->
            val sent = request["params"]!!.jsonObject["cookies"]!!.jsonPrimitive.content
            val previous = materials.current
            materials.current = WindowsSignerSession(previous.accountId, previous.revision, previous.expiresAtEpochMillis,
                "synthetic=rotated", previous.material.copy(studioCookies = "synthetic=rotated"))
            JsonObject(response(request) + ("headers" to buildJsonObject {
                put("Cookie", sent)
                put("User-Agent", "synthetic-returned-agent")
            }))
        }
        val result = signing(WindowsSignerBridge(channel, materials, nowMillis = { 0 }))
        assertEquals("synthetic=rotated", result.session.studioCookies)
        assertEquals(mapOf("User-Agent" to "synthetic-returned-agent"), materials.acceptedHeaders)
    }

    @Test fun changedFlatSignerCookiesDoNotRejectTheProofOrReplaceScopedMaterial() = runBlocking {
        val store = WindowsSessionMaterialStore { 0 }.apply {
            register(account, 1_000, listOf(CookieSeed("SAPISID", "synthetic-before", ".google.com")),
                "synthetic-agent", "synthetic-key")
        }
        val channel = Channel { request -> JsonObject(response(request) + ("headers" to buildJsonObject {
            put("cOoKiE", "SAPISID=synthetic-worker-only")
            put("X-Goog-AuthUser", "0")
        })) }
        val bridge = WindowsSignerBridge(channel, store, nowMillis = { 0 })
        val before = bridge.material(account)
        val signed = signing(bridge)
        assertTrue(signed.proof.startsWith("!"))
        assertEquals(before.upstreamCookies, signed.session.upstreamCookies)
        assertEquals(before.studioCookies, signed.session.studioCookies)
        assertTrue(channel.abandoned.isEmpty())

        bridge.acceptCookies(account, Playground.RPC + "/GenerateContent",
            listOf("SAPISID=synthetic-scoped-update; Domain=.google.com; Path=/; Secure"))
        assertEquals("SAPISID=synthetic-scoped-update", bridge.material(account).upstreamCookies)
    }

    @Test fun aReplyForAnotherAccountSelectorCannotUpdateTheSession() = runBlocking {
        val materials = Materials()
        val channel = Channel { request -> JsonObject(response(request) + ("headers" to buildJsonObject {
            put("x-goog-authuser", "1")
        })) }
        assertFailsWith<WindowsSignerSessionException> {
            signing(WindowsSignerBridge(channel, materials, nowMillis = { 0 }))
        }
        assertEquals(0, materials.writes)
    }

    @Test fun omittedHeadersArePassedAsEmptyMap() = runBlocking {
        val materials = Materials()
        val channel = Channel { JsonObject(response(it).filterKeys { key -> key != "headers" }) }
        val result = signing(WindowsSignerBridge(channel, materials, nowMillis = { 0 }))
        assertEquals(emptyMap(), materials.acceptedHeaders)
        assertEquals("synthetic-agent", result.session.userAgent)
        assertEquals(1, materials.writes)
        assertTrue(channel.abandoned.isEmpty())
    }

    @Test fun presentInvalidHeadersAreRejectedBeforeMaterialMerge() = runBlocking {
        val invalid = listOf(JsonNull, JsonPrimitive("invalid"), JsonArray(emptyList()),
            buildJsonObject { put("User-Agent", 17) })
        for (headers in invalid) {
            val materials = Materials()
            val channel = Channel { JsonObject(response(it) + ("headers" to headers)) }
            assertFailsWith<WindowsSignerProtocolException> {
                signing(WindowsSignerBridge(channel, materials, nowMillis = { 0 }))
            }
            assertEquals(0, materials.writes)
            assertEquals(channel.requests.map { it["id"]!!.jsonPrimitive.long }, channel.abandoned)
        }
    }

    @Test fun twoBridgesShareChannelOwnedIdsAcrossConcurrentRequests() = runBlocking {
        val firstEntered = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val channel = Channel {
            if (it["params"]!!.jsonObject["model"] == JsonPrimitive("first-bridge-model")) {
                firstEntered.complete(Unit)
                releaseFirst.await()
            }
            response(it)
        }
        val firstBridge = WindowsSignerBridge(channel, Materials(), nowMillis = { 0 })
        val secondBridge = WindowsSignerBridge(channel, Materials(), nowMillis = { 0 })
        val first = async { signing(firstBridge, "first-bridge-model") }
        firstEntered.await()
        val second = async { signing(secondBridge, "second-bridge-model") }
        second.await()
        releaseFirst.complete(Unit)
        first.await()
        val ids = channel.requests.map { it["id"]!!.jsonPrimitive.long }
        assertEquals(2, ids.size)
        assertEquals(ids.size, ids.toSet().size)
        assertTrue(ids.all { it > 0 })
        assertEquals(listOf("first-bridge-model", "second-bridge-model"),
            channel.requests.map { it["params"]!!.jsonObject["model"]!!.jsonPrimitive.content })
        assertTrue(channel.abandoned.isEmpty())
    }

    @Test fun missingRequestScopeFailsBeforeMint() = runBlocking {
        val channel = Channel { response(it) }
        val bridge = WindowsSignerBridge(channel, Materials(), nowMillis = { 0 })
        assertFailsWith<WindowsSignerProtocolException> { bridge.sign(account, digest, false, "") }
        assertTrue(channel.requests.isEmpty())
    }

    @Test fun wrongResponseIdCannotUpdateMaterial() = runBlocking {
        val materials = Materials()
        val channel = Channel { response(it, id = it["id"]!!.jsonPrimitive.long + 1) }
        assertFailsWith<WindowsSignerProtocolException> {
            signing(WindowsSignerBridge(channel, materials, nowMillis = { 0 }))
        }
        assertEquals(0, materials.writes)
        assertEquals(channel.requests.map { it["id"]!!.jsonPrimitive.long }, channel.abandoned)
    }

    @Test fun changedRevisionAndExpiredRepliesAreRejectedBeforeMerge() = runBlocking {
        for (change in listOf("revision", "expiry")) {
            val materials = Materials()
            var clock = 0L
            val channel = Channel {
                if (change == "revision") materials.current = snapshot(revision = "revision-2") else clock = 1_000
                response(it)
            }
            assertFailsWith<WindowsSignerSessionException> {
                signing(WindowsSignerBridge(channel, materials, nowMillis = { clock }))
            }
            assertEquals(0, materials.writes)
            assertEquals(channel.requests.map { it["id"]!!.jsonPrimitive.long }, channel.abandoned)
        }
    }

    @Test fun timeoutAbandonsOnlyPendingRequest() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val channel = Channel { entered.complete(Unit); awaitCancellation() }
        val materials = Materials()
        val bridge = WindowsSignerBridge(channel, materials, timeoutMillis = 100, nowMillis = { 0 })
        assertFailsWith<TimeoutCancellationException> { signing(bridge) }
        assertTrue(entered.isCompleted)
        assertEquals(channel.requests.map { it["id"]!!.jsonPrimitive.long }, channel.abandoned)
        assertEquals(0, materials.writes)
        // The same channel remains usable; the interface has no shutdown or kill operation.
        assertEquals("synthetic-agent", bridge.material(account).userAgent)
    }

    @Test fun cancellationDiscardsWaiterWithoutChangingSession() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val channel = Channel { entered.complete(Unit); awaitCancellation() }
        val materials = Materials()
        val child = async { signing(WindowsSignerBridge(channel, materials, nowMillis = { 0 })) }
        entered.await()
        child.cancelAndJoin()
        assertEquals(channel.requests.map { it["id"]!!.jsonPrimitive.long }, channel.abandoned)
        assertEquals(0, materials.writes)
    }

    @Test fun concurrentModelsStayInTheirOwnRequestScopes() = runBlocking {
        val arrived = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val channel = Channel {
            if (it["params"]!!.jsonObject["model"] == JsonPrimitive("model-one")) {
                arrived.complete(Unit)
                release.await()
            }
            response(it)
        }
        val bridge = WindowsSignerBridge(channel, Materials(), nowMillis = { 0 })
        val first = async { signing(bridge, "model-one") }
        arrived.await()
        val second = async { signing(bridge, "model-two") }
        second.await()
        release.complete(Unit)
        first.await()
        assertEquals(2, channel.requests.map { it["id"]!!.jsonPrimitive.long }.toSet().size)
        assertEquals(listOf("model-one", "model-two"), channel.requests.map { it["params"]!!.jsonObject["model"]!!.jsonPrimitive.content })
        assertTrue(channel.abandoned.isEmpty())
    }
}

