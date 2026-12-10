package com.gggateway.windows.signing

import com.gggateway.gateway.Account
import com.gggateway.gateway.CookieSeed
import com.gggateway.gateway.Playground
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class WindowsSessionMaterialStoreTest {
    private val account = Account(id = "invented-account", revision = "revision-one", authUser = 2)
    private val upstreamHost = "alkalimakersuite-pa.clients6.google.com"
    private val initialTemplates = mapOf("Accept-Language" to "zh-CN", "X-Goog-Ext-Keep" to "invented-keep")
    private fun seeds(value: String = "invented-private-cookie") = listOf(
        CookieSeed("SAPISID", value, ".google.com"),
        CookieSeed("SID", "invented-studio-only", "aistudio.google.com"),
        CookieSeed("UP", "invented-upstream-only", upstreamHost),
        CookieSeed("RPC", "invented-rpc-only", ".clients6.google.com", "/\$rpc"),
        CookieSeed("LOCAL", "invented-user-two", "aistudio.google.com", "/u/2"),
    )
    private fun WindowsSessionMaterialStore.seed(
        supplied: Account = account, value: String = "invented-private-cookie", expires: Long = 1_000,
    ) = register(supplied, expires, seeds(value), "invented-agent", "invented-private-api-key", initialTemplates)

    @Test fun derivesHostAndPathScopedHeadersWithoutFlatCookiePromotion() = runBlocking {
        val store = WindowsSessionMaterialStore { 0 }.apply { seed() }
        val session = store.snapshot(account.id, false)
        assertEquals("RPC=invented-rpc-only; SAPISID=invented-private-cookie; UP=invented-upstream-only", session.material.upstreamCookies)
        assertEquals("LOCAL=invented-user-two; SAPISID=invented-private-cookie; SID=invented-studio-only", session.material.studioCookies)
        assertEquals(session.material.studioCookies, session.signerCookies)
        assertFalse(session.material.upstreamCookies.contains("studio-only"))
        assertFalse(session.material.studioCookies.contains("upstream-only"))
    }

    @Test fun orderedSetCookieUpdatesStayWithTheirAccountAndDomain() = runBlocking {
        val other = account.copy(id = "other-invented-account")
        val store = WindowsSessionMaterialStore { 0 }.apply { seed(); seed(other, "other-private-cookie") }
        store.acceptCookies(account.id, account.revision, "${Playground.RPC}/GenerateContent", listOf(
            "TOKEN=first; Path=/\$rpc; Secure", "TOKEN=last; Path=/\$rpc; Secure",
            "DROP=discard; Path=/; Secure", "DROP=; Path=/; Max-Age=0; Secure",
            "SID=invented-upstream-sid; Path=/; Secure",
            "STOLEN=discard; Domain=aistudio.google.com; Path=/; Secure",
            "PARTITIONED=discard; Path=/; Secure; Partitioned",
        ), false)
        val material = store.snapshot(account.id, false).material
        assertTrue(material.upstreamCookies.contains("TOKEN=last"))
        assertTrue(material.upstreamCookies.contains("SID=invented-upstream-sid"))
        assertFalse(listOf("TOKEN=first", "DROP=", "STOLEN=", "PARTITIONED=").any(material.upstreamCookies::contains))
        assertTrue(material.studioCookies.endsWith("SID=invented-studio-only"))
        assertTrue(store.snapshot(other.id, false).material.upstreamCookies.contains("other-private-cookie"))
        assertFalse(store.snapshot(other.id, false).material.upstreamCookies.contains("TOKEN="))
    }

    @Test fun missingExpiryEditingAndSupportFailClosedAndOfflineOnlyAllowsDisabled(): Unit = runBlocking {
        var now = 0L
        val store = WindowsSessionMaterialStore { now }
        assertFailsWith<WindowsSignerSessionException> { store.snapshot(account.id, true) }
        store.seed(account.copy(enabled = false))
        assertTrue(store.supportsAccount(account))
        assertFalse(store.supportsAccount(account.copy(revision = "stale")))
        assertFailsWith<WindowsSignerSessionException> { store.snapshot(account.id, false) }
        store.snapshot(account.id, true)
        store.acceptCookies(account.id, account.revision, Playground.ORIGIN, listOf("OFFLINE=allowed; Secure"), true)
        assertTrue(store.snapshot(account.id, true).material.studioCookies.contains("OFFLINE=allowed"))
        store.setStatus(account.id, account.revision, editing = true)
        assertTrue(store.isEditing(account.id))
        assertFailsWith<WindowsSignerSessionException> { store.snapshot(account.id, true) }
        store.setStatus(account.id, account.revision, editing = false, supported = false)
        assertFalse(store.supportsAccount(account))
        assertFailsWith<WindowsSignerSessionException> { store.snapshot(account.id, true) }
        store.setStatus(account.id, account.revision, enabled = true, supported = true)
        now = 1_000
        assertFailsWith<WindowsSignerSessionException> { store.snapshot(account.id, true) }
        assertFailsWith<WindowsSignerSessionException> { store.afterSigning(account.id, account.revision, emptyMap()) }
    }

    @Test fun partialCaseInsensitiveHeadersPreserveEstablishedMaterialAndWhitelistTemplates() = runBlocking {
        val store = WindowsSessionMaterialStore { 0 }.apply { seed() }
        val first = store.snapshot(account.id, false)
        assertEquals(first.material, store.afterSigning(account.id, account.revision, emptyMap()).material)
        val merged = store.afterSigning(account.id, account.revision, mapOf(
            "USER-Agent" to "invented-next-agent", "X-GOOG-AUTHUSER" to "3", "x-Goog-Api-Key" to "invented-next-key",
            "ACCEPT-language" to "en-US", "X-Goog-Ext-New" to "invented-ext",
            "Authorization" to "invented-unused-authorization", "Cookie" to first.material.upstreamCookies,
            "Host" to "invented-ignored.invalid",
        )).material
        assertEquals(3, merged.authUser)
        assertEquals("invented-next-agent", merged.userAgent)
        assertEquals("invented-next-key", merged.apiKey)
        assertEquals("en-US", merged.templateHeaders["accept-language"])
        assertEquals("invented-keep", merged.templateHeaders["x-goog-ext-keep"])
        assertEquals("invented-ext", merged.templateHeaders["x-goog-ext-new"])
        assertFalse(merged.templateHeaders.keys.any { it in setOf("authorization", "cookie", "host") })
        assertFalse(merged.studioCookies.contains("LOCAL="))
        assertEquals(first.material.upstreamCookies, merged.upstreamCookies)
    }

    @Test fun invalidPartialHeadersAndAmbiguousCookiesNeverPartiallyMutateState() = runBlocking {
        val store = WindowsSessionMaterialStore { 0 }.apply { seed() }
        val original = store.snapshot(account.id, false).material
        val invalid = listOf(
            mapOf("User-Agent" to "invented-changed", "X-Goog-AuthUser" to "wrong"),
            mapOf("User-Agent" to "invented-changed", "X-Goog-Api-Key" to ""),
            mapOf("User-Agent" to "invented-changed", "Accept" to "bad\r\nheader"),
            mapOf("User-Agent" to "invented-changed", "user-agent" to "conflict"),
            mapOf("User-Agent" to "invented-changed", "Cookie" to "SAPISID=unscoped-replacement"),
        )
        for (headers in invalid) {
            assertFailsWith<WindowsSignerSessionException> { store.afterSigning(account.id, account.revision, headers) }
            assertEquals(original, store.snapshot(account.id, false).material)
        }
    }

    @Test fun replacementRejectsConcurrentOldMergeAndRevisionReuse(): Unit = runBlocking {
        val store = WindowsSessionMaterialStore { 0 }.apply { seed() }
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val headers = object : AbstractMap<String, String>() {
            override val entries: Set<Map.Entry<String, String>> get() {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                return mapOf("User-Agent" to "obsolete-agent").entries
            }
        }
        val merge = async(Dispatchers.Default) { runCatching { store.afterSigning(account.id, account.revision, headers) } }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            store.seed(account.copy(revision = "revision-two"), "invented-replacement")
        } finally { release.countDown() }
        assertIs<WindowsSignerSessionException>(merge.await().exceptionOrNull())
        assertEquals("invented-agent", store.snapshot(account.id, false).material.userAgent)
        assertTrue(store.snapshot(account.id, false).material.upstreamCookies.contains("invented-replacement"))
        assertFailsWith<WindowsSignerSessionException> { store.seed() }
        assertFailsWith<WindowsSignerSessionException> {
            store.acceptCookies(account.id, account.revision, Playground.ORIGIN, listOf("LATE=discard; Secure"), true)
        }
    }

    @Test fun cancellationImmediatelyBeforeCommitPreservesMaterial() = runBlocking {
        val job = Job()
        var cancelAtCommit = false
        var clockReads = 0
        val store = WindowsSessionMaterialStore {
            if (cancelAtCommit && ++clockReads == 3) job.cancel()
            0
        }.apply { seed() }
        val before = store.snapshot(account.id, false).material
        assertFailsWith<CancellationException> {
            withContext(job) {
                cancelAtCommit = true
                store.afterSigning(account.id, account.revision, mapOf("User-Agent" to "cancelled-agent"))
            }
        }
        cancelAtCommit = false
        assertEquals(before, store.snapshot(account.id, false).material)
    }

    @Test fun descriptionsAndFailuresDoNotDiscloseRegisteredValues() = runBlocking {
        val store = WindowsSessionMaterialStore { 0 }.apply { seed() }
        val session = store.snapshot(account.id, false)
        val failure = assertFailsWith<WindowsSignerSessionException> {
            store.afterSigning(account.id, account.revision, mapOf("Cookie" to "SAPISID=invented-private-cookie-new"))
        }
        val descriptions = "$store $session $failure"
        assertFalse(descriptions.contains("invented-private-cookie"))
        assertFalse(descriptions.contains("invented-private-api-key"))
        assertFalse(descriptions.contains(account.id))
    }
}
