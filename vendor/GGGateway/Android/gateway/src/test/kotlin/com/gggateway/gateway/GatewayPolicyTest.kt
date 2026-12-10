package com.gggateway.gateway

import kotlinx.coroutines.runBlocking
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GatewayPolicyTest {
    @Test fun importsBrowserExpirationAndSessionVariants() {
        val now = 1_700_000_000L
        val imported = CookieImport.parse("""
            [
              {"name":"SAPISID","value":"fixture","domain":".google.com","expirationDate":0},
              {"name":"SID","value":"session","domain":".accounts.google.com","session":true,"expires":0},
              {"name":"HSID","value":"millis","expires":1700000060000},
              {"name":"SSID","value":"expired","expires":0}
            ]
        """, now).associateBy(CookieSeed::name)
        assertEquals(setOf("SAPISID", "SID", "HSID"), imported.keys)
        assertNull(imported["SAPISID"]?.expires)
        assertNull(imported["SID"]?.expires)
        assertEquals(".accounts.google.com", imported["SID"]?.domain)
        assertEquals(now + 60, imported["HSID"]?.expires)
        assertEquals(".accounts.google.com", CookieImport.parse("""
            [{"name":"SAPISID","value":"fixture","domain":".accounts.google.com","session":true}]
        """, now).single().domain)
    }

    @Test fun recognizesNetscapeRowsAndImportedCookieHeaderWithTabs() {
        assertTrue(CookieImport.parse(".google.com\ttrue\t/\ttrue\t0\tSAPISID\tfixture").single().secure)
        assertEquals(listOf("SAPISID", "SID"), CookieImport.parse("Cookie:\tSAPISID=fixture;\tSID=second").map(CookieSeed::name))
    }

    @Test fun authenticationUsesTheSameAsciiCookiesItSends() {
        val studioOnly = SessionMaterial("SID=fixture", "SAPISID=studio", 0, "Fixture", "fixture")
        assertFalse(studioOnly.hasLogin)
        val session = studioOnly.copy(
            upstreamCookies = "broken=值; SAPISID=upstream; SID=fixture",
            userAgent = "Fixture 设备",
            templateHeaders = mapOf("accept-language" to "en\r\n", "x-goog-ext- invalid" to "fixture"),
        )
        val clock = Instant.ofEpochSecond(1_700_000_000)
        val headers = session.headers(clock)
        assertTrue(session.hasLogin)
        assertEquals("SAPISID=upstream; SID=fixture", headers["cookie"])
        assertEquals("Fixture", headers["user-agent"])
        assertEquals("en", headers["accept-language"])
        assertNull(headers["x-goog-ext- invalid"])
        assertTrue(headers["authorization"].orEmpty().startsWith("SAPISIDHASH ${clock.epochSecond}_${shaHex("SHA-1", "${clock.epochSecond} upstream ${Playground.ORIGIN}")}"))
    }

    @Test fun keyNormalizationFailsClosedAndCooldownPruningPersistsOnlyChanges() = runBlocking {
        assertTrue(LocalApiKey.matches(" gemini-fixture ", "gemini-\tfixture"))
        assertFalse(LocalApiKey.matches("", ""))
        val account = Account(cooldowns = mapOf("expired" to Cooldown(9), "active" to Cooldown(11)))
        val saved = mutableListOf<GatewayPreferences>()
        val state = GatewayState(GatewayPreferences(accounts = listOf(account))) { saved.add(it) }
        state.pruneExpiredCooldowns(10)
        state.pruneExpiredCooldowns(10)
        assertEquals(setOf("active"), state.account(account.id)?.cooldowns?.keys)
        assertEquals(1, saved.size)
    }

    @Test fun browserUserAgentStripsWebViewMarkersAndKeepsChromeVersion() {
        val standard = "Mozilla/5.0 (Linux; Android 15; Pixel 9 Build/AP3A; wv) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/131.0.6778.135 Mobile Safari/537.36"
        assertEquals(
            "Mozilla/5.0 (Linux; Android 15; Pixel 9 Build/AP3A) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.6778.135 Mobile Safari/537.36",
            BrowserUserAgent.fromWebView(standard),
        )
        val reduced = "Mozilla/5.0 (Linux; Android 10; K; wv) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/134.0.0.0 Mobile Safari/537.36"
        assertEquals(
            "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Mobile Safari/537.36",
            BrowserUserAgent.fromWebView(reduced),
        )
        val nonAsciiModel = "Mozilla/5.0 (Linux; Android 15; 旗舰版; wv) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/135.0.0.0 Mobile Safari/537.36"
        assertEquals(
            "Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/135.0.0.0 Mobile Safari/537.36",
            BrowserUserAgent.fromWebView(nonAsciiModel),
        )
        assertTrue(BrowserUserAgent.fromWebView("").contains("Chrome/"))
        assertFalse(BrowserUserAgent.fromWebView(standard).contains("; wv"))
        assertFalse(BrowserUserAgent.fromWebView(standard).contains("Version/"))
    }
}
