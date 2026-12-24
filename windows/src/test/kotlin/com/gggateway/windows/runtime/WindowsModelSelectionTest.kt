package com.gggateway.windows.runtime

import com.gggateway.gateway.ApiProtocol
import com.gggateway.gateway.Catalog
import com.gggateway.gateway.CatalogEntry
import com.gggateway.gateway.CatalogModel
import com.gggateway.gateway.boolean
import com.gggateway.gateway.get
import com.gggateway.gateway.items
import com.gggateway.gateway.text
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WindowsModelSelectionTest {
    private val catalog = Catalog(listOf(
        "gemini-2.5-pro", "gemini-3-flash-preview", "gemini-3.0-pro", "gemini-3.1-pro-preview",
        "gemini-4-carbon", "gemini-3.10-flash-lite", "gemini-4-argon", "gemini-5-future", "gemma-4",
        "gemini-3.8-flash", "gemini-4-neon", "gemini-3.5-flash-lite", "gemini-4-hydrogen",
    ).map { CatalogEntry(CatalogModel(it), setOf("synthetic")) }, false)

    @Test fun catalogOrdersFakeBeforeLiveAndUsesFamilyRankWithinEachGroup() {
        val normal = listOf(
            "gemini-3.5-flash-lite", "gemini-3.10-flash-lite", "gemini-3.8-flash", "gemini-3.1-pro-preview",
            "gemini-4-hydrogen", "gemini-4-neon", "gemini-4-argon", "gemini-4-carbon", "gemini-5-future",
        )
        val expected = normal.map { "假流式-" + it } + normal
        val choices = WindowsModelSelection.describe(catalog, null)["models"].items
        val listed = WindowsModelSelection.list(catalog, null, ApiProtocol.OPENAI, emptyMap())["data"].items
        assertEquals(expected, listed.map { it["id"].text })
        assertEquals(expected, choices.map { it["id"].text })
        assertEquals(normal + normal, choices.map { it["baseId"].text })
        assertEquals(List(normal.size) { true } + List(normal.size) { false }, choices.map { it["fakeStream"].boolean })
        assertTrue(choices.all { it["selected"].boolean == true })
        for (id in listOf("pg-gemini-4-argon-low", "pg-gemini-4-argon-latest", "pg-gemma-4"))
            assertFalse(WindowsModelSelection.isAllowedId(id))
    }

    @Test fun unversionedChatModelsUseLiveCapabilitiesAndDisappearWhenRemoved() {
        val incoming = listOf("gemini-helium", "gemini-future-preview", "gemini-robotics-er-2-preview")
        val live = Catalog(incoming.map { CatalogEntry(CatalogModel(it, thinkingLevels = listOf("XHIGH")), setOf("a")) }, false)
        val ids = WindowsModelSelection.knownIds(live)
        assertEquals(setOf("gemini-helium", "gemini-future-preview", "假流式-gemini-helium", "假流式-gemini-future-preview"), ids)
        assertEquals("XHIGH", WindowsModelSelection.resolve(live, "假流式-gemini-helium-xhigh")?.thinking)
        assertNull(WindowsModelSelection.resolve(live, "gemini-helium-low"))
        assertNull(WindowsModelSelection.resolve(live, "gemini-4-argon"))
    }

    @Test fun selectedModelsOnlyChangeTheListAndDoNotAlterThinkingSuffixResolution() {
        fun ids(saved: Set<String>?) =
            WindowsModelSelection.list(catalog, saved, ApiProtocol.OPENAI, emptyMap())["data"].items.map { it["id"].text }
        assertEquals(listOf("假流式-gemini-4-argon", "gemini-4-argon"), ids(setOf("pg-gemini-4-argon")))
        assertEquals(listOf("gemini-4-argon"), ids(setOf("gemini-4-argon")))
        assertEquals(listOf("假流式-gemini-4-argon"), ids(setOf("假流式-gemini-4-argon")))
        assertTrue(ids(emptySet()).isEmpty())
        for (id in listOf("gemini-4-argon-low", "pg-gemini-4-argon-low", "假流式-gemini-4-argon-low")) {
            val spec = assertNotNull(WindowsModelSelection.resolve(catalog, id))
            assertEquals("gemini-4-argon", spec.model.name)
            assertEquals("LOW", spec.thinking)
            assertEquals(id, spec.requestId)
        }
        assertNull(WindowsModelSelection.resolve(catalog, "假流式-gemini-4-argon-xhigh"))
        val page = WindowsModelSelection.list(catalog, null, ApiProtocol.GEMINI, mapOf("pageSize" to "1"))
        val next = page["nextPageToken"].text!!
        val following = WindowsModelSelection.list(catalog, null, ApiProtocol.GEMINI, mapOf("pageToken" to next))
        assertEquals("models/假流式-gemini-3.5-flash-lite", page["models"].items.first()["name"].text)
        assertEquals("models/假流式-gemini-3.10-flash-lite", following["models"].items.first()["name"].text)
    }
}
