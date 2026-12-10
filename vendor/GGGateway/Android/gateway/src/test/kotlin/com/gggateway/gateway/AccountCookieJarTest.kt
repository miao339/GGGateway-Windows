// Windows preview modifications by miao339, 2026-12-10. See NOTICE.md and LICENSE.
package com.gggateway.gateway

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AccountCookieJarTest {
    @Test fun importedCookiesKeepTheirHostPathExpiryAndSecureScope() {
        val cookies = CookieImport.parse("""
            {"cookies":[
                {"name":"SAPISID","value":"wide","domain":".google.com"},
                {"name":"SAPISID","value":"specific","domain":"aistudio.google.com","hostOnly":true,"path":"/u/1"},
                {"name":"SID","value":"expired","domain":".google.com","expires":1}
            ]}
        """.trimIndent())
        assertEquals("SAPISID=specific; SAPISID=wide", AccountCookieJar.header(cookies, "https://aistudio.google.com/u/1/chat"))
        assertEquals("SAPISID=wide", AccountCookieJar.header(cookies, "https://accounts.google.com/u/1/chat"))
        assertEquals("SAPISID=wide", AccountCookieJar.header(cookies, "https://aistudio.google.com/u/10/chat"))
        assertEquals("", AccountCookieJar.header(cookies, "http://aistudio.google.com/u/1/chat"))
        assertEquals("", AccountCookieJar.header(cookies, "https://google.com.example.invalid/"))
    }

    @Test fun browserSnapshotPreservesCanonicalHostOnlyAndDomainCookies() {
        val cookies = AccountCookieJar.restore(emptyList(), "https://aistudio.google.com/", listOf(
            "SAPISID=shared; domain=.google.com; path=/; Secure; HttpOnly",
            "SID=host; domain=aistudio.google.com; path=/; Secure; SameSite=Lax",
        ))
        assertEquals("SAPISID=shared; SID=host", AccountCookieJar.header(cookies, "https://aistudio.google.com/"))
        assertTrue(AccountCookieJar.matchesBrowserAuthentication(cookies, "https://aistudio.google.com/", "SID=host; SAPISID=shared"))
        assertEquals("SAPISID=shared", AccountCookieJar.header(cookies, "https://sub.aistudio.google.com/"))
        assertTrue(cookies.first().httpOnly)
        assertEquals("Lax", cookies.last().sameSite)
    }

    @Test fun browserExportToleratesUnrelatedCookiesAndChecksAuthenticationScopes() {
        val url = "https://aistudio.google.com/u/1/chat"
        val cookies = AccountCookieJar.restore(emptyList(), url, listOf(
            "SAPISID=shared; domain=.google.com; path=/; Secure",
            "SAPISID=account; domain=aistudio.google.com; path=/u/1; Secure",
            "__Secure-1PSID=session; domain=.google.com; path=/; Secure; HttpOnly",
            "preferences=browser; domain=aistudio.google.com; path=/; Secure; Partitioned",
            "setting=stored; domain=aistudio.google.com; path=/; Secure",
        ))
        assertFalse(cookies.any { it.name == "preferences" })
        assertTrue(AccountCookieJar.matchesBrowserAuthentication(cookies, url,
            "preferences=browser; SAPISID=account; setting=changed; __Secure-1PSID=session; SAPISID=shared"))
        assertFalse(AccountCookieJar.matchesBrowserAuthentication(cookies, url,
            "SAPISID=shared; SAPISID=account; __Secure-1PSID=session"))
        assertFalse(AccountCookieJar.matchesBrowserAuthentication(cookies, url,
            "SAPISID=account; SAPISID=shared; __Secure-1PSID=other"))
        assertFalse(AccountCookieJar.matchesBrowserAuthentication(cookies, url,
            "SAPISID=account; SAPISID=shared; __Secure-1PSID=session; SID=missing-from-export"))
    }

    @Test fun renewalsUpdateOnlyTheAccountAndCredentialRevisionThatIssuedTheRequest() = runBlocking {
        val a = Account(label = "A", cookieSource = AccountCookieSource.JAR, storedCookies = listOf(CookieSeed("SAPISID", "a", ".google.com")))
        val b = Account(label = "B", cookieSource = AccountCookieSource.JAR, storedCookies = listOf(CookieSeed("SAPISID", "b", ".google.com")))
        val state = GatewayState(GatewayPreferences(accounts = listOf(a, b))) {}
        val url = "https://aistudio.google.com/"
        suspend fun renew(account: Account, header: String) {
            state.updateAccount(account.id, account.revision) {
                it.copy(storedCookies = AccountCookieJar.accept(it.storedCookies, url, listOf(header)))
            }
        }
        renew(a, "SAPISID=renewed; Domain=google.com; Path=/; Secure")
        assertEquals("SAPISID=renewed", AccountCookieJar.header(state.account(a.id)!!.storedCookies, url))
        assertEquals("SAPISID=b", AccountCookieJar.header(state.account(b.id)!!.storedCookies, url))
        state.updateAccount(a.id, a.revision) { it.replaceLogin(signedIn = false) }
        renew(a, "SAPISID=late; Domain=google.com; Path=/; Secure")
        assertEquals("", AccountCookieJar.header(state.account(a.id)!!.storedCookies, url))
        renew(b, "SAPISID=; Domain=google.com; Path=/; Max-Age=0")
        assertEquals("", AccountCookieJar.header(state.account(b.id)!!.storedCookies, url))
        assertFalse(a.storedCookies.first().toString().contains("content="))
    }

    @Test fun fromBrowserCookieLookupRecoversExactScopesPathsAndBrowserOrder() {
        val originUrl = "https://aistudio.google.com/"
        val chatUrl = "https://aistudio.google.com/u/1/prompts/new_chat?temporary=true&model=gemini-3.8-flash"
        val rpcGenUrl = "${Playground.RPC}/GenerateContent"
        val rpcListUrl = "${Playground.RPC}/ListModels"
        val metadataUrl = "https://metadata.clients6.google.com/"
        val accountsUrl = "https://accounts.google.com/"
        val urls = listOf(rpcGenUrl, originUrl, chatUrl, rpcListUrl, metadataUrl, accountsUrl)

        // Simulated RFC 6265 browser cookie store ordered by creation time.
        val browserStore = listOf(
            CookieSeed("SID", "host_sid", "aistudio.google.com", "/"),
            CookieSeed("SAPISID", "shared_sapisid", ".google.com", "/"),
            CookieSeed("__Secure-1PSID", "psid1", ".google.com", "/"),
            CookieSeed("SID", "shared_sid", ".google.com", "/"),
            CookieSeed("__Host-ROOT", "root_only", "google.com", "/"),
            CookieSeed("OSID", "aistudio_osid", "aistudio.google.com", "/"),
            CookieSeed("SAPISID", "u1_sapisid", "aistudio.google.com", "/u/1"),
            CookieSeed("CLIENTS_TOKEN", "clients6_scope", ".clients6.google.com", "/\$rpc"),
            CookieSeed("SLASH_TOKEN", "slash_only", "alkalimakersuite-pa.clients6.google.com", "/\$rpc/"),
            CookieSeed("__Host-GAPS", "gaps_val", "accounts.google.com", "/"),
            CookieSeed("LSID", "lsid_val", "accounts.google.com", "/"),
        )
        fun browserCookieHeader(url: String) = AccountCookieJar.header(browserStore, url)

        val exported = AccountCookieJar.fromBrowserCookieLookup(urls, getCookie = ::browserCookieHeader)

        // __Host-ROOT on google.com is never promoted to .google.com.
        assertFalse(exported.any { it.name == "__Host-ROOT" })
        // Exact domain and path scopes are recovered.
        assertTrue(exported.any { it.name == "SAPISID" && it.content == "shared_sapisid" && it.domain == ".google.com" && it.path == "/" })
        assertTrue(exported.any { it.name == "SAPISID" && it.content == "u1_sapisid" && it.domain == "aistudio.google.com" && it.path == "/u/1" })
        assertTrue(exported.any { it.name == "CLIENTS_TOKEN" && it.domain == ".clients6.google.com" && it.path == "/\$rpc" })
        assertTrue(exported.any { it.name == "SLASH_TOKEN" && it.domain == "alkalimakersuite-pa.clients6.google.com" && it.path == "/\$rpc/" })
        assertTrue(exported.any { it.name == "OSID" && it.domain == "aistudio.google.com" && it.path == "/" })
        assertTrue(exported.any { it.name == "__Host-GAPS" && it.domain == "accounts.google.com" && it.path == "/" })

        // Every URL reproduces the exact browser Cookie header and authentication order.
        for (url in urls) {
            assertEquals(browserCookieHeader(url), AccountCookieJar.header(exported, url), "Header mismatch for $url")
            assertTrue(AccountCookieJar.matchesBrowserAuthentication(exported, url, browserCookieHeader(url)))
        }
        // Trailing-slash vs non-trailing-slash path separation stays exact.
        assertFalse(AccountCookieJar.header(exported, "${Playground.UPSTREAM}/\$rpc").contains("SLASH_TOKEN="))
        assertTrue(AccountCookieJar.header(exported, "${Playground.UPSTREAM}/\$rpc/").contains("SLASH_TOKEN=slash_only"))
    }

    @Test fun rootCookieDeletionOrUpdatePreservesNarrowPathCookiesAndRotationReplacesExactScope() {
        val rpcGenUrl = "${Playground.RPC}/GenerateContent"
        val rpcListUrl = "${Playground.RPC}/ListModels"
        val originUrl = "https://aistudio.google.com/"
        val urls = listOf(rpcGenUrl, rpcListUrl, originUrl)

        val browserStore = listOf(
            CookieSeed("SAPISID", "root_sapisid", ".google.com", "/"),
            CookieSeed(
                "SAPISID",
                "rpc_sapisid",
                "alkalimakersuite-pa.clients6.google.com",
                "/\$rpc/google.internal.alkali.applications.makersuite.v1.MakerSuiteService",
            ),
            CookieSeed("SIDCC", "old_rpc_sidcc", "alkalimakersuite-pa.clients6.google.com", "/\$rpc"),
            CookieSeed("__Secure-1PSIDCC", "old_domain_sidcc", ".clients6.google.com", "/\$rpc"),
        )
        val exported = AccountCookieJar.fromBrowserCookieLookup(urls) { AccountCookieJar.header(browserStore, it) }

        // 1. Deleting root SAPISID must NOT delete the valid narrow-path RPC SAPISID (RFC 6265 §5.3).
        val afterRootDelete = AccountCookieJar.accept(
            exported,
            rpcGenUrl,
            listOf("SAPISID=; Domain=.google.com; Path=/; Max-Age=0"),
        )
        assertFalse(AccountCookieJar.header(afterRootDelete, originUrl).contains("SAPISID="))
        assertTrue(AccountCookieJar.header(afterRootDelete, rpcGenUrl).contains("SAPISID=rpc_sapisid"))
        assertTrue(AccountCookieJar.header(afterRootDelete, rpcListUrl).contains("SAPISID=rpc_sapisid"))

        // 2. Updating root SAPISID keeps the narrow-path SAPISID ahead of the renewed root cookie.
        val afterRootUpdate = AccountCookieJar.accept(
            exported,
            rpcGenUrl,
            listOf("SAPISID=new_root_sapisid; Domain=.google.com; Path=/; Secure"),
        )
        assertEquals(
            "SAPISID=rpc_sapisid; SIDCC=old_rpc_sidcc; __Secure-1PSIDCC=old_domain_sidcc; SAPISID=new_root_sapisid",
            AccountCookieJar.header(afterRootUpdate, rpcGenUrl),
        )

        // 3. Rotating both host-only and domain cookies on their real /$rpc path replaces them in place without shadowing.
        val afterSidccRotate = AccountCookieJar.accept(
            exported,
            rpcGenUrl,
            listOf(
                "SIDCC=fresh_rpc_sidcc; Path=/\$rpc; Secure",
                "__Secure-1PSIDCC=fresh_domain_sidcc; Domain=clients6.google.com; Path=/\$rpc; Secure",
            ),
        )
        assertTrue(AccountCookieJar.header(afterSidccRotate, rpcGenUrl).contains("SIDCC=fresh_rpc_sidcc"))
        assertFalse(AccountCookieJar.header(afterSidccRotate, rpcGenUrl).contains("SIDCC=old_rpc_sidcc"))
        assertTrue(AccountCookieJar.header(afterSidccRotate, rpcGenUrl).contains("__Secure-1PSIDCC=fresh_domain_sidcc"))
        assertFalse(AccountCookieJar.header(afterSidccRotate, rpcGenUrl).contains("__Secure-1PSIDCC=old_domain_sidcc"))
        assertTrue(AccountCookieJar.header(afterSidccRotate, rpcListUrl).contains("SIDCC=fresh_rpc_sidcc"))
        assertFalse(AccountCookieJar.header(afterSidccRotate, rpcListUrl).contains("SIDCC=old_rpc_sidcc"))
        assertTrue(AccountCookieJar.header(afterSidccRotate, rpcListUrl).contains("__Secure-1PSIDCC=fresh_domain_sidcc"))
        assertFalse(AccountCookieJar.header(afterSidccRotate, rpcListUrl).contains("__Secure-1PSIDCC=old_domain_sidcc"))
    }

    @Test fun identicalHostOnlyCookiesAcrossAllProbedHostsNeverPromoteToWildcardGoogleDomain() {
        val originUrl = "https://aistudio.google.com/"
        val rpcUrl = "${Playground.RPC}/GenerateContent"
        val metadataUrl = "https://metadata.clients6.google.com/"
        val accountsUrl = "https://accounts.google.com/"
        val otherHostUrl = "https://www.google.com/"
        val unprobedUrl = "https://unprobed.google.com/"
        val urls = listOf(originUrl, rpcUrl, metadataUrl, accountsUrl)

        val browserStore = listOf(
            // Genuine .google.com cookie -> SHOULD match unprobed Google subdomains like www.google.com.
            CookieSeed("SAPISID", "real_wildcard", ".google.com", "/"),
            // Host-only cookie with the exact same name & value on EVERY probed host (and google.com),
            // NOT actually a .google.com cookie -> must NEVER be promoted or sent to unprobed subdomains.
            CookieSeed("__Secure-1PSIDRTS", "same_host_only", "google.com", "/"),
            CookieSeed("__Secure-1PSIDRTS", "same_host_only", "aistudio.google.com", "/"),
            CookieSeed("__Secure-1PSIDRTS", "same_host_only", "alkalimakersuite-pa.clients6.google.com", "/"),
            CookieSeed("__Secure-1PSIDRTS", "same_host_only", "metadata.clients6.google.com", "/"),
            CookieSeed("__Secure-1PSIDRTS", "same_host_only", "accounts.google.com", "/"),
            CookieSeed("SID", "host_only_everywhere", "aistudio.google.com", "/"),
            CookieSeed("SID", "host_only_everywhere", "alkalimakersuite-pa.clients6.google.com", "/"),
            CookieSeed("SID", "host_only_everywhere", "metadata.clients6.google.com", "/"),
            CookieSeed("SID", "host_only_everywhere", "accounts.google.com", "/"),
            // .clients6.google.com domain cookie -> shared across clients6 hosts, never leaked elsewhere.
            CookieSeed("C6_AUTH", "c6_val", ".clients6.google.com", "/"),
        )
        fun browserCookieHeader(url: String) = AccountCookieJar.header(browserStore, url)

        val exported = AccountCookieJar.fromBrowserCookieLookup(urls, getCookie = ::browserCookieHeader)

        // Probed hosts match browser exactly.
        for (url in urls) {
            assertEquals(browserCookieHeader(url), AccountCookieJar.header(exported, url))
            assertTrue(AccountCookieJar.matchesBrowserAuthentication(exported, url, browserCookieHeader(url)))
        }
        // Unprobed subdomains receive ONLY genuine .google.com cookies, never host-only or .clients6 cookies.
        assertEquals("SAPISID=real_wildcard", AccountCookieJar.header(exported, otherHostUrl))
        assertEquals("SAPISID=real_wildcard", AccountCookieJar.header(exported, unprobedUrl))
        assertFalse(AccountCookieJar.header(exported, originUrl).contains("C6_AUTH="))
        assertTrue(AccountCookieJar.header(exported, metadataUrl).contains("C6_AUTH=c6_val"))
    }

    @Test fun deepPathSameNameCookiesAndInterleavedDuplicatesPreserveExactAuthOrder() {
        val originUrl = "https://aistudio.google.com/"
        val rpcPath = "/\$rpc/google.internal.alkali.applications.makersuite.v1.MakerSuiteService/GenerateContent"
        val rpcGenUrl = "${Playground.UPSTREAM}$rpcPath"
        val urls = listOf(originUrl, rpcGenUrl)

        // Creation-time ordered store with 4 same-name SAPISID cookies at the SAME deep path
        // plus interleaved duplicate values [v1, v2, v1] at root path.
        val browserStore = listOf(
            CookieSeed("SAPISID", "deep_host_first", "alkalimakersuite-pa.clients6.google.com", rpcPath),
            CookieSeed("SAPISID", "deep_c6_second", ".clients6.google.com", rpcPath),
            CookieSeed("SAPISID", "deep_sub_third", ".alkalimakersuite-pa.clients6.google.com", rpcPath),
            CookieSeed("SAPISID", "deep_google_fourth", ".google.com", rpcPath),
            CookieSeed("SAPISID", "root_shared", ".google.com", "/"),
            CookieSeed("SID", "dup_v1", ".google.com", "/"),
            CookieSeed("SID", "mid_v2", ".aistudio.google.com", "/"),
            CookieSeed("SID", "dup_v1", "aistudio.google.com", "/"),
        )
        fun browserCookieHeader(url: String) = AccountCookieJar.header(browserStore, url)

        val exported = AccountCookieJar.fromBrowserCookieLookup(urls, getCookie = ::browserCookieHeader)

        assertEquals(
            "SAPISID=deep_host_first; SAPISID=deep_c6_second; SAPISID=deep_sub_third; SAPISID=deep_google_fourth; SAPISID=root_shared; SID=dup_v1",
            AccountCookieJar.header(exported, rpcGenUrl),
        )
        assertEquals(
            "SAPISID=root_shared; SID=dup_v1; SID=mid_v2; SID=dup_v1",
            AccountCookieJar.header(exported, originUrl),
        )
        assertTrue(AccountCookieJar.matchesBrowserAuthentication(exported, rpcGenUrl, browserCookieHeader(rpcGenUrl)))
        assertTrue(AccountCookieJar.matchesBrowserAuthentication(exported, originUrl, browserCookieHeader(originUrl)))
    }
}
