package com.gggateway.gateway

import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.PriorityQueue
import java.util.UUID

/** The caller supplies exactly one account's cookies and stores the returned state with that account. */
object AccountCookieJar {
    private val authenticationCookieNames = setOf(
        "SID", "HSID", "SSID", "APISID", "SAPISID", "LSID", "OSID", "SIDCC",
        "__Secure-1PAPISID", "__Secure-3PAPISID", "__Secure-1PSID", "__Secure-3PSID",
        "__Secure-1PSIDTS", "__Secure-3PSIDTS", "__Secure-1PSIDCC", "__Secure-3PSIDCC",
    )

    private data class DomainScope(val cookieDomain: String, val probeHost: String) {
        val isHostOnly: Boolean get() = !cookieDomain.startsWith('.')
        val dotCount: Int get() = cookieDomain.count { it == '.' }
    }

    fun header(cookies: List<CookieSeed>, url: String, now: Long = System.currentTimeMillis() / 1000): String {
        val target = url.toHttpUrlOrNull() ?: return ""
        if (!CookieImport.allowedDomain(target.host)) return ""
        return cookies.asSequence()
            .filter { it.expires == null || it.expires > now }
            .mapNotNull { it.matchingCookie() }
            .filter { it.matches(target) }
            .sortedByDescending { it.path.length }
            .joinToString("; ") { "${it.name}=${it.value}" }
    }

    fun accept(cookies: List<CookieSeed>, url: String, headers: List<String>): List<CookieSeed> =
        merge(cookies, url, headers, browserSnapshot = false)

    fun restore(cookies: List<CookieSeed>, url: String, headers: List<String>): List<CookieSeed> =
        merge(cookies, url, headers, browserSnapshot = true)

    /**
     * Reconstructs exact `(domain, path)` [CookieSeed] entries from `CookieManager.getCookie(url)`
     * on older WebViews where `CookieManagerCompat.getCookieInfo` is unavailable.
     *
     * Because `CookieManager.getCookie` performs a purely local RFC 6265 lookup without network I/O,
     * querying an unvisited synthetic subdomain label (`<probeLabel>.<domain>`) across each ancestor
     * domain and path prefix separates domain cookies (`.google.com`, `.clients6.google.com`, `.<host>`)
     * from host-only cookies (`<host>`) and recovers exact paths and browser order without guessing.
     */
    fun fromBrowserCookieLookup(
        urls: List<String>,
        probeLabel: String = "gg-probe-${UUID.randomUUID().toString().replace("-", "").take(16)}",
        getCookie: (String) -> String,
    ): List<CookieSeed> {
        val targets = urls.mapNotNull { raw ->
            val parsed = raw.toHttpUrlOrNull()?.takeIf { it.isHttps && CookieImport.allowedDomain(it.host) }
                ?: return@mapNotNull null
            val path = parsed.encodedPath.ifEmpty { "/" }
            if (!isValidCookiePath(path)) return@mapNotNull null
            parsed.host.lowercase() to path
        }
        if (targets.isEmpty()) return emptyList()

        val distinctHosts = targets.map { it.first }.distinct()
        val leafPathsByScope = LinkedHashMap<DomainScope, LinkedHashSet<String>>()
        for ((host, path) in targets) {
            for (scope in domainScopes(host, probeLabel)) {
                val paths = leafPathsByScope.getOrPut(scope) { LinkedHashSet() }
                paths.add("/")
                paths.add(path)
            }
        }

        val sortedScopes = leafPathsByScope.keys.sortedWith(
            compareBy<DomainScope> { it.isHostOnly }
                .thenBy { it.dotCount }
                .thenBy { it.cookieDomain },
        )

        val observedByUrl = HashMap<String, List<Pair<String, String>>>()
        fun query(probeHost: String, path: String): List<Pair<String, String>> {
            val url = "https://$probeHost$path"
            return observedByUrl.getOrPut(url) { CookieImport.parseHeader(getCookie(url)) }
        }

        val discovered = LinkedHashMap<Triple<String, String, String>, CookieSeed>()
        val discoveredCookies = ArrayList<Pair<CookieSeed, Cookie>>()

        for (scope in sortedScopes) {
            val leafPaths = leafPathsByScope[scope].orEmpty()
            val rootObserved = query(scope.probeHost, "/")
            val pathsToInspect = LinkedHashSet<String>()
            pathsToInspect.add("/")
            for (leafPath in leafPaths) {
                if (leafPath == "/") continue
                if (query(scope.probeHost, leafPath) != rootObserved) {
                    pathsToInspect.addAll(pathPrefixes(leafPath))
                }
            }
            for (path in pathsToInspect.sortedBy { it.length }) {
                if (!isValidCookiePath(path)) continue
                val probeUrl = "https://${scope.probeHost}$path".toHttpUrlOrNull() ?: continue
                val observed = query(scope.probeHost, path)
                if (observed.isEmpty()) continue

                val alreadyMatched = HashMap<Pair<String, String>, Int>()
                for ((seed, cookie) in discoveredCookies) {
                    if (cookie.matches(probeUrl)) {
                        val pair = seed.name to seed.content
                        alreadyMatched[pair] = (alreadyMatched[pair] ?: 0) + 1
                    }
                }

                for (pair in observed) {
                    val remaining = alreadyMatched[pair] ?: 0
                    if (remaining > 0) {
                        alreadyMatched[pair] = remaining - 1
                        continue
                    }
                    val seed = CookieSeed(
                        name = pair.first,
                        content = pair.second,
                        domain = scope.cookieDomain,
                        path = path,
                        secure = true,
                    )
                    if (seed.key() !in discovered) {
                        val compiled = seed.matchingCookie() ?: continue
                        discovered[seed.key()] = seed
                        discoveredCookies.add(seed to compiled)
                    }
                }
            }
        }

        if (discovered.size <= 1) return discovered.values.toList()

        // Restore exact browser creation-time order among all cookies sharing the same path.
        val groupedByPath = discovered.values.groupBy { it.path }
        val orderedByPath = HashMap<String, ArrayDeque<CookieSeed>>()
        for ((path, seeds) in groupedByPath) {
            if (seeds.size > 1) {
                orderedByPath[path] = ArrayDeque(orderPathGroup(path, seeds, distinctHosts, probeLabel, ::query))
            }
        }

        return discovered.values.map { seed ->
            orderedByPath[seed.path]?.removeFirst() ?: seed
        }
    }

    private fun orderPathGroup(
        path: String,
        group: List<CookieSeed>,
        hosts: List<String>,
        probeLabel: String,
        query: (String, String) -> List<Pair<String, String>>,
    ): List<CookieSeed> {
        val indexByKey = group.withIndex().associate { (idx, seed) -> seed.key() to idx }
        val seedsByDomain = group.groupBy { it.domain }
        val edges = Array(group.size) { LinkedHashSet<Int>() }
        val inDegree = IntArray(group.size)

        fun addEdge(fromSeed: CookieSeed, toSeed: CookieSeed) {
            val from = indexByKey[fromSeed.key()] ?: return
            val to = indexByKey[toSeed.key()] ?: return
            if (from != to && edges[from].add(to)) {
                inDegree[to]++
            }
        }

        // Preserve observed order within each individual domain scope.
        for (domainSeeds in seedsByDomain.values) {
            for (i in 0 until domainSeeds.lastIndex) {
                addEdge(domainSeeds[i], domainSeeds[i + 1])
            }
        }

        for (host in hosts) {
            val buckets = domainScopes(host, probeLabel).mapNotNull { scope ->
                seedsByDomain[scope.cookieDomain]?.takeIf { it.isNotEmpty() }?.let { scope to it }
            }
            if (buckets.size < 2) continue

            var chain = buckets.first().second
            for ((scope, added) in buckets.drop(1)) {
                // At request path == `path`, no cookie with a longer path can match,
                // so all cookies with `cookie.path == path` form the exact leading slice.
                val observedSlice = query(scope.probeHost, path).take(chain.size + added.size)
                chain = interleaveToMatch(chain, added, observedSlice) ?: (chain + added)
            }

            for (i in 0 until chain.lastIndex) {
                addEdge(chain[i], chain[i + 1])
            }
        }

        val ready = PriorityQueue<Int>()
        for (i in group.indices) {
            if (inDegree[i] == 0) ready.add(i)
        }
        val ordered = ArrayList<CookieSeed>(group.size)
        val visited = BooleanArray(group.size)
        while (ready.isNotEmpty()) {
            val u = ready.poll()
            visited[u] = true
            ordered.add(group[u])
            for (v in edges[u]) {
                if (--inDegree[v] == 0) ready.add(v)
            }
        }
        for (i in group.indices) {
            if (!visited[i]) ordered.add(group[i])
        }
        return ordered
    }

    private fun interleaveToMatch(
        first: List<CookieSeed>,
        second: List<CookieSeed>,
        target: List<Pair<String, String>>,
    ): List<CookieSeed>? {
        val n = first.size
        val m = second.size
        if (n + m != target.size) return null
        val canMatch = Array(n + 1) { BooleanArray(m + 1) }
        canMatch[n][m] = true
        for (i in n downTo 0) {
            for (j in m downTo 0) {
                if (i == n && j == m) continue
                val expected = target[i + j]
                val takeFirst = i < n && first[i].name == expected.first && first[i].content == expected.second && canMatch[i + 1][j]
                val takeSecond = j < m && second[j].name == expected.first && second[j].content == expected.second && canMatch[i][j + 1]
                canMatch[i][j] = takeFirst || takeSecond
            }
        }
        if (!canMatch[0][0]) return null
        val merged = ArrayList<CookieSeed>(n + m)
        var i = 0
        var j = 0
        while (i < n || j < m) {
            val expected = target[i + j]
            if (i < n && first[i].name == expected.first && first[i].content == expected.second && canMatch[i + 1][j]) {
                merged.add(first[i++])
            } else {
                merged.add(second[j++])
            }
        }
        return merged
    }

    private fun domainScopes(host: String, probeLabel: String): List<DomainScope> {
        val normalized = host.lowercase()
        val labels = normalized.split('.')
        val scopes = ArrayList<DomainScope>(labels.size)
        for (suffixLen in 2..labels.size) {
            val suffix = labels.takeLast(suffixLen).joinToString(".")
            if (!CookieImport.allowedDomain(suffix)) continue
            val probeHost = "$probeLabel.$suffix"
            if (probeHost.length <= 253 && CookieImport.allowedDomain(probeHost)) {
                scopes.add(DomainScope(cookieDomain = ".$suffix", probeHost = probeHost))
            }
        }
        scopes.add(DomainScope(cookieDomain = normalized, probeHost = normalized))
        return scopes
    }

    private fun pathPrefixes(path: String): List<String> {
        if (path.isEmpty() || !path.startsWith('/')) return listOf("/")
        val prefixes = LinkedHashSet<String>()
        prefixes.add("/")
        var index = 1
        while (index < path.length) {
            if (path[index] == '/') {
                prefixes.add(path.substring(0, index))
                prefixes.add(path.substring(0, index + 1))
            }
            index++
        }
        prefixes.add(path)
        return prefixes.toList()
    }

    private fun isValidCookiePath(path: String): Boolean =
        path.startsWith('/') && path.all { it in '!'..'~' && it != ';' && it != '?' && it != '#' }

    fun matchesBrowserAuthentication(cookies: List<CookieSeed>, url: String, browserHeader: String): Boolean {
        // Preserve the order of same-name authentication cookies across scopes.
        fun byName(value: String) = CookieImport.parseHeader(value)
            .filter { it.first in authenticationCookieNames }
            .groupBy({ it.first }, { it.second })
        return byName(header(cookies, url)) == byName(browserHeader)
    }

    private fun merge(cookies: List<CookieSeed>, url: String, headers: List<String>, browserSnapshot: Boolean): List<CookieSeed> {
        val source = url.toHttpUrlOrNull()?.takeIf { it.isHttps && CookieImport.allowedDomain(it.host) } ?: return cookies
        val now = System.currentTimeMillis()
        val current = cookies.filter { it.expires == null || it.expires > now / 1000 }.associateByTo(linkedMapOf()) { it.key() }
        for (header in headers) {
            val attributes = header.split(';').drop(1).associate {
                it.substringBefore('=').trim().lowercase() to it.substringAfter('=', "").trim()
            }
            // A partitioned cookie requires a partition key, which an account jar cannot infer.
            if ("partitioned" in attributes) continue
            val cookie = Cookie.parse(source, header) ?: continue
            if (!CookieImport.allowedDomain(cookie.domain)) continue
            // WebView exports the canonical domain, including a leading dot only for domain cookies.
            val hostOnly = if (browserSnapshot) attributes["domain"]?.startsWith('.') != true else cookie.hostOnly
            if (hostOnly && cookie.domain != source.host) continue
            val record = CookieSeed(
                name = cookie.name,
                content = cookie.value,
                domain = if (hostOnly) cookie.domain else ".${cookie.domain}",
                path = cookie.path,
                expires = if (cookie.persistent) cookie.expiresAt / 1000 else null,
                secure = cookie.secure,
                httpOnly = cookie.httpOnly,
                sameSite = attributes["samesite"]?.lowercase()?.replaceFirstChar(Char::uppercaseChar)
                    ?.takeIf { it in setOf("Lax", "Strict", "None") },
            )
            if (cookie.expiresAt <= now) current.remove(record.key()) else current[record.key()] = record
        }
        return current.values.toList()
    }

    private fun CookieSeed.key() = Triple(name, domain, path)

    private fun CookieSeed.matchingCookie(): Cookie? = runCatching {
        require(CookieImport.allowedDomain(domain))
        val builder = Cookie.Builder().name(name).value(content).path(path)
        if (domain.startsWith('.')) builder.domain(domain.removePrefix(".")) else builder.hostOnlyDomain(domain)
        if (secure) builder.secure()
        builder.build()
    }.getOrNull()
}
