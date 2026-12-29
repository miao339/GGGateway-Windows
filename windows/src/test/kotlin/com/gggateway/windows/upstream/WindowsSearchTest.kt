package com.gggateway.windows.upstream

import com.gggateway.gateway.*
import kotlinx.serialization.json.*
import kotlin.test.*

class WindowsSearchTest {
    private fun tools(extra: String, native: Boolean = false): List<JsonElement> {
        val chat = if (native) """"contents":[{"role":"user","parts":[{"text":"test"}]}]"""
            else """"messages":[{"role":"user","content":"test"}]"""
        val raw = parseJson("{$chat,$extra}") as JsonObject
        val protocol = if (native) ApiProtocol.GEMINI else ApiProtocol.OPENAI
        val spec = ModelSpec("gemini-4-hydrogen", CatalogModel("gemini-4-hydrogen"))
        val converted = RequestConversion.gemini(protocol, normalizeSearchTools(raw), spec, ThoughtSignatures())
        return WireEncoder.encode(converted, spec.model.name).at(6).items
    }

    @Test fun searchIsExplicitAndDeduplicated() {
        for (flags in listOf(
            """"web_search":true""", """"enable_web_search":true""", """"web_search_options":{}""",
            """"tools":[{"type":"web_search"}]""", """"tools":[{"type":"web_search_preview"}]""",
            """"tools":[{"type":"web_search_20250305"}]""",
            """"tools":[{"google_search":{}},{"googleSearch":{}},{"type":"google_search"}]""",
        )) for (native in listOf(false, true)) {
            val result = tools(flags, native)
            assertEquals(1, result.size, flags)
            assertNotNull(result.first().at(3), flags)
        }
    }

    @Test fun disabledOrMissingSearchStaysOff() {
        for (flags in listOf(
            """"stream":true""", """"web_search":false""", """"tools":[{"googleSearch":false}]""",
            """"tools":[{"type":"web_search","enabled":false}]""",
            """"web_search_options":{},"tool_choice":"none"""",
            """"tools":[{"type":"web_search"}],"tool_choice":{"type":"NONE"}""",
            """"web_search_options":{"enabled":false}""", """"web_search":{"enabled":false}""",
        )) for (native in listOf(false, true)) assertTrue(tools(flags, native).isEmpty(), flags)
    }

    @Test fun keepLocalToolsIntact() {
        val function = """{"type":"function","function":{"name":"web_search","parameters":{"type":"object"}}}"""
        val base = tools(""""tools":[$function]""")
        assertTrue(base.isNotEmpty())
        assertTrue(base.none { it.at(3).present != null })
        assertEquals(base, tools(""""tools":[$function,{"type":"web_search"}]""").filterNot { it.at(3).present != null })
    }
}
