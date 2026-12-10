package com.gggateway.gateway

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.nio.file.Files
import java.time.Instant
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ProtocolTest {
    @Test fun nativeAliasesDoNotRewriteToolBusinessFields() {
        val body = parseJson("""
          {
            "contents":[{"role":"model","parts":[{"function_call":{"name":"query","args":{"top_k":3,"mime_type":"custom"}}}]}],
            "tools":[{"function_declarations":[{"name":"query","parameters":{"type":"object","properties":{"top_k":{"type":"integer"},"mime_type":{"type":"string"}},"required":["top_k","missing"]}}]}],
            "generationConfig": null,
            "generation_config":{"thinking_config":{"thinking_level":"xhigh"}}
          }
        """) as JsonObject
        val spec = ModelSpec("pg-gemini-4-neon-xhigh", CatalogModel("gemini-4-neon"), "XHIGH")
        val gemini = RequestConversion.gemini(ApiProtocol.GEMINI, body, spec, ThoughtSignatures())
        assertEquals(3, gemini["contents"].at(0)["parts"].at(0)["functionCall"]["args"]["top_k"].integer)
        val request = WireEncoder.encode(gemini, spec.model.name)
        assertEquals(6, request.at(3).at(16).at(3).integer)
        val schema = request.at(6).at(0).at(1).at(0).at(2)
        assertEquals(listOf("top_k"), schema.at(7).items.map { it.text })
        assertEquals(setOf("top_k", "mime_type"), schema.at(6).items.map { it.at(0).text }.toSet())
        assertNotNull(request.at(1).at(0).at(0).at(0).at(14).text)
    }

    @Test fun nullableUnionAndAllOfPreservePropertiesWhileRefsStayBounded() {
        val schema = parseJson("""
          {"allOf": [
            {"required":["one","two","missing"],"properties":{"one":{"anyOf":[{"type":"string"},{"type":"null"}]}}},
            {"properties":{"two":{"type":["integer","null"]},"node":{"${'$'}ref":"#/${'$'}defs/Node"}}}
          ], "${'$'}defs":{"Node":{"type":"object","properties":{"left":{"${'$'}ref":"#/${'$'}defs/Node"},"right":{"${'$'}ref":"#/${'$'}defs/Node"}}}}}
        """) as JsonObject
        val cleaned = ToolSchema.clean(schema)
        assertEquals(setOf("one", "two"), cleaned["required"].items.map { it.text }.toSet())
        assertEquals(true, cleaned["properties"]["one"]["nullable"].boolean)
        assertEquals("INTEGER", cleaned["properties"]["two"]["type"].text)
        assertTrue(cleaned.toString().length < 2000)
    }

    @Test fun nestedAllOfAndReferencedNullAreResolvedBeforeRequiredFiltering() {
        val schema = parseJson("""
          {
            "allOf":[
              {"properties":{"params":{"required":["host","port","missing"],"properties":{
                "host":{"anyOf":[{"type":"string"},{"${'$'}ref":"#/${'$'}defs/nothing"}]}
              }}}},
              {"properties":{"params":{"type":"object","properties":{"port":{"type":"integer"}}}}}
            ],
            "${'$'}defs":{"nothing":{"type":"null"}}
          }
        """) as JsonObject
        val fields = ToolSchema.clean(schema)["properties"]["params"]
        assertEquals(listOf("host", "port"), fields["required"].items.map { it.text })
        assertEquals(setOf("host", "port"), fields["properties"].fields.keys)
        assertEquals("STRING", fields["properties"]["host"]["type"].text)
        assertEquals(true, fields["properties"]["host"]["nullable"].boolean)
    }

    @Test fun legacyThinkingSuffixUsesBudgetOnTheWire() {
        val defaultCatalog = Catalog.merge(emptyList())
        assertNull(defaultCatalog.resolve("pg-gemini-2.5-flash-low"))
        assertNull(defaultCatalog.resolve("pg-gemini-2.5-flash-nothinking"))
        assertNull(defaultCatalog.resolve("pg-gemini-2.5-flash-lite-nothinking"))
        assertNull(defaultCatalog.resolve("pg-gemini-2.5-pro-nothinking"))
        assertNull(defaultCatalog.resolve("pg-gemini-4-neon-nothinking"))
        val spec = ModelSpec("pg-gemini-2.5-flash-low", CatalogModel("gemini-2.5-flash"), thinking = "LOW")
        val request = parseJson("""{"contents":[{"parts":[{"text":"test"}]}],"generationConfig":{"thinkingConfig":{"thinkingLevel":"HIGH","thinkingBudget":3000}}}""") as JsonObject
        val gemini = RequestConversion.gemini(ApiProtocol.GEMINI, request, spec, ThoughtSignatures())
        val thinking = WireEncoder.encode(gemini, spec.model.name).at(3).at(16)
        assertEquals(1024, thinking.at(1).integer)
        assertNull(thinking.at(3).present)
    }

    @Test fun nativeLegacyThinkingLevelsUseBudgetAndPreserveExplicitBudget() {
        assertNull(Catalog.merge(emptyList()).resolve("pg-gemini-2.5-pro"))
        assertNull(Catalog.merge(emptyList()).resolve("pg-gemini-2.5-flash"))
        assertNull(Catalog.merge(emptyList()).resolve("pg-gemini-2.5-flash-lite"))
        val spec = ModelSpec("pg-gemma-4-31b-it", CatalogModel("gemma-4-31b-it", thinkingLevels = emptyList()))
        for ((fields, expected) in listOf(
            "\"thinkingLevel\":\"LOW\"" to 1024,
            "\"thinkingLevel\":\"HIGH\",\"thinkingBudget\":3000" to 3000,
        )) {
            val body = parseJson("""{"contents":[{"parts":[{"text":"test"}]}],"generationConfig":{"thinkingConfig":{$fields}}}""") as JsonObject
            val converted = RequestConversion.gemini(ApiProtocol.GEMINI, body, spec, ThoughtSignatures())
            val thinking = WireEncoder.encode(converted, spec.model.name).at(3).at(16)
            assertEquals(expected, thinking.at(1).integer)
            assertNull(thinking.at(3).present)
        }
    }

    @Test fun thinkingSuffixOverridesExplicitDisabledThinkingAndLevelModelsClampDisabledToLowestLevel() {
        val suffixed = assertNotNull(Catalog.merge(emptyList()).resolve("pg-gemini-4-neon-high"))
        for ((protocol, raw) in mapOf(
            ApiProtocol.OPENAI to """{"messages":[{"role":"user","content":"test"}],"reasoning_effort":"none"}""",
            ApiProtocol.GEMINI to """{"contents":[{"parts":[{"text":"test"}]}],"generationConfig":{"thinkingConfig":{"thinkingBudget":0}}}""",
        )) {
            val gemini = RequestConversion.gemini(protocol, parseJson(raw) as JsonObject, suffixed, ThoughtSignatures())
            val thinkingConfig = gemini["generationConfig"]["thinkingConfig"]
            assertEquals(true, thinkingConfig["includeThoughts"].boolean)
            assertEquals("HIGH", thinkingConfig["thinkingLevel"].text)
            assertNull(thinkingConfig["thinkingBudget"].present)
            val wire = WireEncoder.encode(gemini, suffixed.model.name).at(3).at(16)
            assertEquals(1, wire.at(0).integer)
            assertNull(wire.at(1).present)
            assertEquals(3, wire.at(3).integer)
        }

        val nativeNoneWithSuffix = RequestConversion.gemini(
            ApiProtocol.GEMINI,
            parseJson("""{"contents":[{"parts":[{"text":"test"}]}],"generationConfig":{"thinkingConfig":{"thinkingLevel":"NONE"}}}""") as JsonObject,
            suffixed,
            ThoughtSignatures(),
        )
        assertEquals(true, nativeNoneWithSuffix["generationConfig"]["thinkingConfig"]["includeThoughts"].boolean)
        assertEquals("HIGH", nativeNoneWithSuffix["generationConfig"]["thinkingConfig"]["thinkingLevel"].text)

        val explicitHideOpenAI = RequestConversion.gemini(
            ApiProtocol.OPENAI,
            parseJson("""{"messages":[{"role":"user","content":"test"}],"reasoning_effort":"none","include_thoughts":false}""") as JsonObject,
            suffixed,
            ThoughtSignatures(),
        )
        assertEquals(false, explicitHideOpenAI["generationConfig"]["thinkingConfig"]["includeThoughts"].boolean)
        assertEquals("HIGH", explicitHideOpenAI["generationConfig"]["thinkingConfig"]["thinkingLevel"].text)

        val explicitHideGemini = RequestConversion.gemini(
            ApiProtocol.GEMINI,
            parseJson("""{"contents":[{"parts":[{"text":"test"}]}],"generationConfig":{"thinkingConfig":{"thinkingBudget":0,"includeThoughts":false}}}""") as JsonObject,
            suffixed,
            ThoughtSignatures(),
        )
        assertEquals(false, explicitHideGemini["generationConfig"]["thinkingConfig"]["includeThoughts"].boolean)
        assertEquals("HIGH", explicitHideGemini["generationConfig"]["thinkingConfig"]["thinkingLevel"].text)

        val base = assertNotNull(Catalog.merge(emptyList()).resolve("pg-gemini-4-neon"))
        for ((protocol, raw) in listOf(
            ApiProtocol.OPENAI to """{"messages":[{"role":"user","content":"test"}],"reasoning_effort":"none"}""",
            ApiProtocol.OPENAI to """{"messages":[{"role":"user","content":"test"}],"thinking_budget":0.0}""",
            ApiProtocol.OPENAI to """{"messages":[{"role":"user","content":"test"}],"thinking_budget":"0"}""",
            ApiProtocol.GEMINI to """{"contents":[{"parts":[{"text":"test"}]}],"generationConfig":{"thinkingConfig":{"thinkingBudget":0}}}""",
            ApiProtocol.GEMINI to """{"contents":[{"parts":[{"text":"test"}]}],"generationConfig":{"thinkingConfig":{"thinkingBudget":0.0}}}""",
            ApiProtocol.GEMINI to """{"contents":[{"parts":[{"text":"test"}]}],"generationConfig":{"thinkingConfig":{"thinkingBudget":"0"}}}""",
        )) {
            val gemini = RequestConversion.gemini(protocol, parseJson(raw) as JsonObject, base, ThoughtSignatures())
            val thinkingConfig = gemini["generationConfig"]["thinkingConfig"]
            assertEquals(true, thinkingConfig["includeThoughts"].boolean)
            assertEquals("LOW", thinkingConfig["thinkingLevel"].text)
            assertNull(thinkingConfig["thinkingBudget"].present)
            val wire = WireEncoder.encode(gemini, base.model.name).at(3).at(16)
            assertEquals(1, wire.at(0).integer)
            assertNull(wire.at(1).present)
            assertEquals(1, wire.at(3).integer)
        }
        assertEquals(1024, JsonPrimitive("1024").wholeInt)
        assertNull(JsonPrimitive("0.5").wholeInt)

        val clampedExplicitHide = RequestConversion.gemini(
            ApiProtocol.OPENAI,
            parseJson("""{"messages":[{"role":"user","content":"test"}],"reasoning_effort":"none","include_thoughts":false}""") as JsonObject,
            base,
            ThoughtSignatures(),
        )
        assertEquals(false, clampedExplicitHide["generationConfig"]["thinkingConfig"]["includeThoughts"].boolean)
        assertEquals("LOW", clampedExplicitHide["generationConfig"]["thinkingConfig"]["thinkingLevel"].text)
        val clampedHideWire = WireEncoder.encode(clampedExplicitHide, base.model.name).at(3).at(16)
        assertEquals(0, clampedHideWire.at(0).integer)
        assertEquals(1, clampedHideWire.at(3).integer)

        val flashBase = assertNotNull(Catalog.merge(emptyList()).resolve("pg-gemini-3-flash-preview"))
        for ((protocol, raw) in listOf(
            ApiProtocol.OPENAI to """{"messages":[{"role":"user","content":"test"}],"thinking":{"type":"disabled"}}""",
            ApiProtocol.GEMINI to """{"contents":[{"parts":[{"text":"test"}]}],"generationConfig":{"thinkingConfig":{"thinkingLevel":"NONE"}}}""",
        )) {
            val gemini = RequestConversion.gemini(protocol, parseJson(raw) as JsonObject, flashBase, ThoughtSignatures())
            val thinkingConfig = gemini["generationConfig"]["thinkingConfig"]
            assertEquals(true, thinkingConfig["includeThoughts"].boolean)
            assertEquals("MINIMAL", thinkingConfig["thinkingLevel"].text)
            assertNull(thinkingConfig["thinkingBudget"].present)
            val wire = WireEncoder.encode(gemini, flashBase.model.name).at(3).at(16)
            assertEquals(1, wire.at(0).integer)
            assertNull(wire.at(1).present)
            assertEquals(4, wire.at(3).integer)
        }

        val legacyBase = ModelSpec("pg-gemini-2.5-flash", CatalogModel("gemini-2.5-flash", thinkingLevels = emptyList()))
        for ((protocol, raw) in listOf(
            ApiProtocol.OPENAI to """{"messages":[{"role":"user","content":"test"}],"reasoning_effort":"none"}""",
            ApiProtocol.GEMINI to """{"contents":[{"parts":[{"text":"test"}]}],"generationConfig":{"thinkingConfig":{"thinkingBudget":0.0}}}""",
            ApiProtocol.GEMINI to """{"contents":[{"parts":[{"text":"test"}]}],"generationConfig":{"thinkingConfig":{"thinkingBudget":"0"}}}""",
        )) {
            val legacyDisabled = RequestConversion.gemini(protocol, parseJson(raw) as JsonObject, legacyBase, ThoughtSignatures())
            val legacyWire = WireEncoder.encode(legacyDisabled, legacyBase.model.name).at(3).at(16)
            assertEquals(0, legacyWire.at(0).integer)
            assertEquals(0, legacyWire.at(1).integer)
            assertNull(legacyWire.at(3).present)
        }
    }

    @Test fun upstreamTransportFailuresClassifyClearly() {
        val cancelBeforeFirst = classifyUpstreamTransportFailure(
            okhttp3.internal.http2.StreamResetException(okhttp3.internal.http2.ErrorCode.CANCEL),
            hadOutput = false,
        )
        assertEquals(502, cancelBeforeFirst.status)
        assertContains(cancelBeforeFirst.message.orEmpty(), "Google 上游主动取消了本次请求")
        assertContains(cancelBeforeFirst.message.orEmpty(), "stream was reset: CANCEL")

        val cancelMidStream = classifyUpstreamTransportFailure(
            okhttp3.internal.http2.StreamResetException(okhttp3.internal.http2.ErrorCode.CANCEL),
            hadOutput = true,
        )
        assertEquals(502, cancelMidStream.status)
        assertContains(cancelMidStream.message.orEmpty(), "生成中途重置了响应流")

        val fakeIp = classifyUpstreamTransportFailure(
            java.net.ConnectException("Failed to connect to alkalimakersuite-pa.clients6.google.com/198.18.0.22:443"),
        )
        assertEquals(502, fakeIp.status)
        assertContains(fakeIp.message.orEmpty(), "Fake-IP")
        assertContains(fakeIp.message.orEmpty(), "198.18.0.22")

        val timeout = classifyUpstreamTransportFailure(java.net.SocketTimeoutException("timeout"))
        assertEquals(504, timeout.status)
        assertContains(timeout.message.orEmpty(), "超时")

        val wrappedCallTimeout = classifyUpstreamTransportFailure(
            java.io.InterruptedIOException("timeout").apply {
                initCause(okhttp3.internal.http2.StreamResetException(okhttp3.internal.http2.ErrorCode.CANCEL))
            },
        )
        assertEquals(504, wrappedCallTimeout.status)
        assertContains(wrappedCallTimeout.message.orEmpty(), "超时")

        val dns = classifyUpstreamTransportFailure(
            java.net.UnknownHostException("Unable to resolve host \"alkalimakersuite-pa.clients6.google.com\""),
        )
        assertEquals(502, dns.status)
        assertContains(dns.message.orEmpty(), "无法解析上游域名")

        val abort = classifyUpstreamTransportFailure(java.net.SocketException("Software caused connection abort"))
        assertEquals(502, abort.status)
        assertContains(abort.message.orEmpty(), "本机网络中断")

        val eofMid = classifyUpstreamTransportFailure(java.io.EOFException("unexpected end of stream"), hadOutput = true)
        assertEquals(502, eofMid.status)
        assertContains(eofMid.message.orEmpty(), "生成中途意外断开连接")
    }

    @Test fun mediaResolutionAndSchemaOrderingAreEncodedOnTheWire() {
        val body = parseJson("""
          {"contents":[{"parts":[{"text":"test"}]}],"generationConfig":{
            "mediaResolution":"MEDIA_RESOLUTION_HIGH",
            "responseSchema":{"type":"object","properties":{"a":{"type":"string"},"b":{"type":"integer"}},
              "propertyOrdering":["b","unknown","b",null,1]}
          }}
        """) as JsonObject
        val config = WireEncoder.encode(body, "gemini-4-neon").at(WireEncoder.CONFIG)
        assertEquals(3, config.at(17).integer)
        assertEquals(listOf("b", "a"), config.at(8).at(6).items.map { it[0].text })
        assertEquals(listOf("b"), config.at(8).at(22).items.map { it.text })
    }

    @Test fun wholeDecimalTokenLimitStillAllowsContinuation() {
        fun request(limit: Double) = wire(WireEncoder.CONFIG to wire(WireEncoder.MAX_TOKENS to value(limit)))
        val model = model("gemini-4-neon", continuationLimit = 1_048_576)
        val plan = assertNotNull(OutputContinuation.create(model, request(65_536.0)))
        assertEquals(65_536L, plan.totalLimit)
        assertEquals(32_768L, plan.request(request(65_536.0)).at(WireEncoder.CONFIG).at(WireEncoder.MAX_TOKENS).long)
        assertNull(OutputContinuation.create(model, request(65_536.5)))
    }

    @Test fun schemaNullOneOfAndSiblingRefsKeepTheirTypes() {
        val schema = parseJson("""
          {"${'$'}ref":"#/${'$'}defs/Field","properties":{
            "related":{"${'$'}ref":"#/${'$'}defs/Field"},
            "optional":{"oneOf":null,"anyOf":[{"type":"string"},{"type":"null"}]}
          },"${'$'}defs":{"Field":{"type":"object","properties":{"name":{"type":"string"}}}}}
        """) as JsonObject
        val fields = ToolSchema.clean(schema)["properties"]
        assertEquals("STRING", fields["related"]["properties"]["name"]["type"].text)
        assertEquals("STRING", fields["optional"]["type"].text)
        assertEquals(true, fields["optional"]["nullable"].boolean)
    }

    @Test fun bufferedOpenAiHonorsGroundingAndLeavesToolOnlyContentEmpty() = runBlocking {
        val spec = ModelSpec("gemini-4-neon", CatalogModel("gemini-4-neon"))
        val sources = wireList(wireList(wireList(value("https://example.com/a"), value("a"))))
        val segment = wireList(value(0), value(0), value(3), value("abc"))
        val grounding = wire(1 to sources, 2 to wireList(wireList(segment, wireList(value(0)))))
        for (include in listOf(true, false)) {
            val response = ResponseConversion(ApiProtocol.OPENAI, spec, false, false, include, false, ThoughtSignatures())
            response.accept(GenerationChunk(parts = listOf(objectOf("text" to value("abc"))), grounding = grounding)) {}
            val annotations = response.clientResponse()["choices"][0]["message"]["annotations"].items
            assertEquals(if (include) 1 else 0, annotations.size)
        }

        val response = ResponseConversion(ApiProtocol.OPENAI, spec, false, false, false, false, ThoughtSignatures())
        val tool = objectOf("functionCall" to objectOf("name" to value("test"), "args" to objectOf()))
        response.accept(GenerationChunk(parts = listOf(tool), finish = "STOP", finishMessage = "upstream diagnostic")) {}
        val choice = response.clientResponse()["choices"][0]
        assertEquals("tool_calls", choice["finish_reason"].text)
        assertEquals("", choice["message"]["content"].text)
        assertEquals(1, choice["message"]["tool_calls"].items.size)
    }

    @Test fun unionsInheritedFromAllOfKeepTheirDeepestBranch() {
        var schema = objectOf("type" to value("string"), "description" to value("deepest branch"))
        repeat(10) {
            schema = objectOf("allOf" to wireList(objectOf("anyOf" to wireList(schema, objectOf("type" to value("integer"))))))
        }
        var normalized: JsonElement? = ToolSchema.clean(schema)
        repeat(10) { normalized = normalized["anyOf"][0] }
        assertEquals("deepest branch", normalized["description"].text)
    }

    @Test fun adaptiveAndExplicitThinkingLevelsUseAvailableControls() {
        val base = parseJson("""{"messages":[{"role":"user","content":"test"}],"thinking":{"type":"adaptive"}}""") as JsonObject
        fun config(model: String, effort: String): JsonElement? {
            val request = JsonObject(base + ("reasoning_effort" to value(effort)!!))
            val converted = RequestConversion.gemini(ApiProtocol.OPENAI, request, ModelSpec(model, CatalogModel(model)), ThoughtSignatures())
            return converted["generationConfig"]["thinkingConfig"]
        }
        assertEquals("XHIGH", config("gemini-4-neon", "xhigh")["thinkingLevel"].text)
        assertEquals("HIGH", config("gemini-4-carbon", "xhigh")["thinkingLevel"].text)
        assertEquals("XHIGH", config("gemini-4-neon", "max")["thinkingLevel"].text)
        assertEquals("HIGH", config("gemini-4-argon", "max")["thinkingLevel"].text)
        assertEquals("LOW", config("gemini-4-argon", "minimal")["thinkingLevel"].text)
        assertEquals("LOW", config("gemini-4-hydrogen", "minimal")["thinkingLevel"].text)
        assertEquals("XHIGH", config("gemini-4-hydrogen", "max")["thinkingLevel"].text)
        assertEquals("MINIMAL", config("gemini-3-flash-preview", "minimal")["thinkingLevel"].text)
        assertEquals("HIGH", config("gemini-3-flash-preview", "xhigh")["thinkingLevel"].text)
        assertEquals("LOW", config("gemini-3.8-flash", "minimal")["thinkingLevel"].text)
        assertNull(config("gemini-4-argon", "turbo")["thinkingLevel"].text)
        assertEquals(32_000, config("gemini-2.5-flash", "xhigh")["thinkingBudget"].integer)
        val disabled = config("gemini-4-neon", " none ")
        assertEquals(true, disabled["includeThoughts"].boolean)
        assertEquals("LOW", disabled["thinkingLevel"].text)
        assertNull(disabled["thinkingBudget"].present)
        val disabledLegacy = config("gemini-2.5-flash", " none ")
        assertEquals(false, disabledLegacy["includeThoughts"].boolean)
        assertEquals(0, disabledLegacy["thinkingBudget"].integer)
        assertNull(disabledLegacy["thinkingLevel"].text)

        val explicit = parseJson("""{"messages":[{"role":"user","content":"test"}],"thinking_level":"MAX"}""") as JsonObject
        val spec = ModelSpec("gemini-4-neon", CatalogModel("gemini-4-neon"))
        val converted = RequestConversion.gemini(ApiProtocol.OPENAI, explicit, spec, ThoughtSignatures())
        assertEquals("XHIGH", converted["generationConfig"]["thinkingConfig"]["thinkingLevel"].text)

        val nativeArgonMinimal = RequestConversion.gemini(
            ApiProtocol.GEMINI,
            parseJson("""{"contents":[{"parts":[{"text":"test"}]}],"generationConfig":{"thinkingConfig":{"thinkingLevel":"MINIMAL"}}}""") as JsonObject,
            ModelSpec("pg-gemini-4-argon", CatalogModel("gemini-4-argon")),
            ThoughtSignatures(),
        )
        assertEquals("LOW", nativeArgonMinimal["generationConfig"]["thinkingConfig"]["thinkingLevel"].text)

        val nativeHydrogenMax = RequestConversion.gemini(
            ApiProtocol.GEMINI,
            parseJson("""{"contents":[{"parts":[{"text":"test"}]}],"generationConfig":{"thinkingConfig":{"thinkingLevel":"MAX"}}}""") as JsonObject,
            ModelSpec("pg-gemini-4-hydrogen", CatalogModel("gemini-4-hydrogen")),
            ThoughtSignatures(),
        )
        assertEquals("XHIGH", nativeHydrogenMax["generationConfig"]["thinkingConfig"]["thinkingLevel"].text)

        val gapModel = CatalogModel("gemini-gap-test", thinkingLevels = listOf("MINIMAL", "HIGH"))
        assertEquals("MINIMAL", gapModel.clampThinkingLevel("low"))
        assertEquals("HIGH", gapModel.clampThinkingLevel("medium"))
        assertEquals("HIGH", gapModel.clampThinkingLevel("max"))
    }

    @Test fun nativeNullThoughtsDefaultsToTrue() {
        val spec = ModelSpec("gemini-4-neon", CatalogModel("gemini-4-neon"))
        val native = parseJson("""{"contents":[{"parts":[{"text":"test"}]}],"generationConfig":{"thinkingConfig":{"includeThoughts":null}}}""") as JsonObject
        val nativeConverted = RequestConversion.gemini(ApiProtocol.GEMINI, native, spec, ThoughtSignatures())
        assertEquals(true, nativeConverted["generationConfig"]["thinkingConfig"]["includeThoughts"].boolean)
    }

    @Test fun nativeUsageStaysInItsFrameAndEmptyGroundingDoesNotEmit() = runBlocking {
        val spec = ModelSpec("gemini-4-neon", CatalogModel("gemini-4-neon"))
        val conversion = ResponseConversion(ApiProtocol.GEMINI, spec, true, true, false, false, ThoughtSignatures())
        val events = mutableListOf<OutputEvent>()
        conversion.accept(GenerationChunk(grounding = wire(0 to wireList(value(""), value(""))), usage = Usage(input = 2))) { events.add(it) }
        assertTrue(events.isEmpty())
        conversion.accept(GenerationChunk(parts = listOf(objectOf("text" to value("answer"))), usage = Usage(input = 2, output = 6))) { events.add(it) }
        conversion.accept(GenerationChunk(finish = "STOP", usage = Usage(input = 2, output = 9))) { events.add(it) }
        conversion.finish { events.add(it) }
        assertEquals(2, events.size)
        assertEquals(6L, events.first().body["usageMetadata"]["candidatesTokenCount"].long)
        assertEquals(9L, events.last().body["usageMetadata"]["candidatesTokenCount"].long)
        assertEquals("STOP", events.last().body["candidates"][0]["finishReason"].text)
    }

    @Test fun openAiExplainsLatchedPromptBlockAndReportsModelNotFound() = runBlocking {
        val spec = ModelSpec("gemini-4-neon", CatalogModel("gemini-4-neon"))
        val conversion = ResponseConversion(ApiProtocol.OPENAI, spec, false, false, false, false, ThoughtSignatures())
        val block = objectOf("blockReason" to value("SAFETY"), "blockReasonMessage" to value("The original block message."))
        conversion.accept(GenerationChunk(feedback = block, finish = "SAFETY")) {}
        conversion.accept(GenerationChunk(feedback = objectOf("blockReason" to value("BLOCK_REASON_UNSPECIFIED")), finish = "STOP")) {}
        val payload = assertNotNull(conversion.clientResponse())
        assertEquals("content_filter", payload["choices"][0]["finish_reason"].text)
        assertEquals("The original block message.", payload["choices"][0]["message"]["content"].text)
        assertEquals("model_not_found", clientError(ApiProtocol.OPENAI, GatewayFailure(404, "Model not found"))["error"]["code"].text)
    }

    @Test fun groundingOnlyEmitsNewlyResolvedSourceIndices() {
        val grounding = Grounding()
        val segment = wireList(value(0), value(0), value(3), value("abc"))
        val support = wireList(segment, wireList(value(0), value(1)), wireList(value(0.9), value(0.8)))
        fun sources(path: String) = wire(1 to wireList(wireList(wireList(value("https://example.com/$path"), value(path)))))
        assertNull(grounding.add(wire(2 to wireList(support))))
        assertEquals(listOf(0), grounding.add(sources("one"))["groundingSupports"][0]["groundingChunkIndices"].items.map { it.integer })
        assertEquals(listOf(1), grounding.add(sources("two"))["groundingSupports"][0]["groundingChunkIndices"].items.map { it.integer })
        val merged = grounding.json()["groundingSupports"].items.single()
        assertEquals(listOf(0, 1), merged["groundingChunkIndices"].items.map { it.integer })
        assertEquals(listOf(0.9, 0.8), merged["confidenceScores"].items.map { it.number })
    }

    @Test fun repeatedDetachedGroundingSupportKeepsItsOriginalSource() {
        val grounding = Grounding()
        val segment = wireList(value(0), value(0), value(3), value("abc"))
        val support = wireList(segment, wireList(value(0)), wireList(value(0.9)))
        fun source(path: String) = wireList(wireList(wireList(value("https://example.com/$path"), value(path))))
        assertNull(grounding.add(wire(2 to wireList(support))))
        assertEquals(listOf(0), grounding.add(wire(1 to source("first")))["groundingSupports"][0]["groundingChunkIndices"].items.map { it.integer })
        val next = grounding.add(wire(1 to source("second"), 2 to wireList(support)))
        assertTrue(next["groundingSupports"].items.isEmpty())
        assertEquals(listOf(0), grounding.json()["groundingSupports"][0]["groundingChunkIndices"].items.map { it.integer })
    }

    @Test fun incrementalGroundingResolvesAllSupportsAgainstCumulativeSourceSlots() {
        val grounding = Grounding()
        fun source(path: String) = wireList(wireList(wireList(value("https://example.com/$path"), value(path))))
        fun support(text: String, vararg indices: Int) = wireList(
            wireList(value(0), value(0), value(text.length), value(text)),
            JsonArray(indices.map { requireNotNull(value(it)) }),
        )
        grounding.add(wire(1 to source("first")))
        val delta = grounding.add(wire(1 to source("second"), 2 to wireList(support("both", 0, 1), support("earlier", 0))))
        assertEquals(listOf(listOf(0, 1), listOf(0)), delta["groundingSupports"].items.map { support ->
            support["groundingChunkIndices"].items.map { it.integer }
        })
        assertEquals(listOf("first", "second"), grounding.json()["groundingChunks"].items.map { it["web"]["title"].text })
    }

    @Test fun emptyDynamicCatalogUsesDeterministicFallbackAndZeroOutputLimitStaysPositive() {
        val account = Account(signedIn = true, models = emptyList())
        val fallback = Catalog.merge(listOf(account))
        assertTrue(fallback.usesDefaults)
        assertEquals(setOf(account.id), fallback.entries.first { it.model.name == "gemini-4-neon" }.accountIds)
        val models = listOf(model("gemini-4-neon"), model("gemini-4-carbon"), model("gemini-3-flash-preview"))
        assertEquals(models.map { it.name }.sorted(), Catalog.merge(listOf(account.copy(models = models))).models.map { it.name })
        val zeroLimit = CatalogModel("gemini-4-neon", outputLimit = 0, continuationLimit = 65_536)
        val continuation = assertNotNull(OutputContinuation.create(zeroLimit, JsonArray(emptyList())))
        assertEquals(32_768L, continuation.roundLimit)
    }

    @Test fun tailMetadataAndContinuationAreScopedToSelectedGeneration() = runBlocking {
        val base = frame("first", 22, usage = Usage(13, 4, 2, 1, 0, 18), generation = 3)
        val noise = frame("other", 1, generation = 4)
        val tail = frame(null, null, checkpoint = "checkpoint", generation = 3)
        val spec = model("gemini-4-carbon", continuationLimit = 1_048_576)
        val requested = wire(3 to wire(3 to value(100_000)))
        val continuation = assertNotNull(OutputContinuation.create(spec, requested))
        val round = OutputRound(continuation, null)
        val seen = mutableListOf<GenerationChunk>()
        WireDecoder().consume(batch(base, noise, tail).byteInputStream()) { seen.add(round.process(it)) }
        assertEquals(listOf("first"), seen.flatMap { it.parts }.map { it["text"].text })
        assertTrue(seen.none { it.finish != null })
        assertEquals("checkpoint", round.next())
        continuation.advance(round.next()!!, round.cumulativeUsage)
        assertEquals(65_536L, continuation.roundLimit)
        assertEquals("checkpoint", continuation.request(JsonArray(emptyList())).at(16).text)
        val next = OutputRound(continuation, round.responseId)
        val final = next.process(GenerationChunk(finish = "STOP", usage = Usage(900, 3, 800, 2, 1, 906)))
        assertEquals(13L, final.usage?.input)
        assertEquals(7L, final.usage?.output)
        assertEquals(24L, final.usage?.total)
    }

    @Test fun blockedPromptCanSelectGenerationAndReceiveItsUsage() = runBlocking {
        val prompt = wire(1 to wire(0 to value(1)), 4 to wire(1 to value(2)))
        val metadata = wire(2 to wire(0 to value(7)), 4 to wire(1 to value(2)))
        val seen = mutableListOf<GenerationChunk>()
        WireDecoder().consume(batch(prompt, metadata).byteInputStream()) { seen.add(it) }
        assertTrue(seen.first().promptBlocked)
        assertEquals(7L, seen.last().usage?.input)
    }

    @Test fun temporaryLimitAndRegionRemainDistinct() {
        val temporary = UpstreamFailure(429, "You've reached your usage limit for this model (resets in 10 hours, 48 minutes).")
        assertEquals(UpstreamFailureKind.TEMPORARY_LIMIT, temporary.kind)
        assertNull(temporary.cooldown("gemini-4-neon"))
        val region = UpstreamFailure(403, "Region not supported.")
        assertEquals(UpstreamFailureKind.REGION, region.kind)
        val topLevelRpcRegion = UpstreamFailure(403, """[7,"Region not supported."]""")
        assertEquals(UpstreamFailureKind.REGION, topLevelRpcRegion.kind)
        assertEquals("Region not supported.", topLevelRpcRegion.message)
        val xssiTopLevelRegion = UpstreamFailure(400, ")]}'\n[9,\"User location is not supported for the API use.\"]")
        assertEquals(UpstreamFailureKind.REGION, xssiTopLevelRegion.kind)
        assertEquals(UpstreamFailureKind.AUTH, UpstreamFailure(403, "The caller does not have permission").kind)
    }

    @Test fun sessionMaterialNormalizesG1TierAcrossModes() {
        val withCapturedUltra = SessionMaterial(
            upstreamCookies = "SAPISID=fixture",
            studioCookies = "SAPISID=fixture",
            authUser = 0,
            userAgent = BrowserUserAgent.FALLBACK,
            apiKey = "fixture-key",
            templateHeaders = mapOf("X-AIStudio-G1-Tier" to "tier2"),
        )
        assertEquals("TIER2", withCapturedUltra.headers(accountTier = AccountTier.UNKNOWN)["x-aistudio-g1-tier"])
        assertEquals("TIER1", withCapturedUltra.headers(accountTier = AccountTier.PRO)["x-aistudio-g1-tier"])
        assertNull(withCapturedUltra.headers(accountTier = AccountTier.FREE)["x-aistudio-g1-tier"])
        assertNull(withCapturedUltra.headers(accountTier = AccountTier.ULTRA, includeTier = false)["x-aistudio-g1-tier"])

        val withCapturedTier0 = withCapturedUltra.copy(templateHeaders = mapOf("X-AIStudio-G1-Tier" to "TIER0"))
        assertNull(withCapturedTier0.headers(accountTier = AccountTier.UNKNOWN)["x-aistudio-g1-tier"])
    }

    @Test fun modelListsUseSameCatalogAndRejectUnsupportedSuffixes() {
        val account = Account(label = "测试", signedIn = true, models = listOf(model("gemini-4-carbon"), model("gemini-4-neon")))
        val catalog = Catalog.merge(listOf(account))
        assertNotNull(catalog.resolve("pg-gemini-4-neon-xhigh"))
        assertNull(catalog.resolve("pg-gemini-4-neon-nothinking"))
        assertNull(catalog.resolve("pg-gemini-4-carbon-minimal"))
        assertNull(catalog.resolve("pg-gemini-4-carbon-nothinking"))
        val first = catalog.list(ApiProtocol.GEMINI, mapOf("pageSize" to "1"))
        assertEquals("pg-gemini-4-carbon", first["nextPageToken"].text)
        assertEquals("models/pg-gemini-4-neon", catalog.list(ApiProtocol.GEMINI, mapOf("pageToken" to first["nextPageToken"].text!!))["models"].at(0)["name"].text)
        assertEquals("pg-gemini-4-carbon", catalog.list(ApiProtocol.OPENAI, emptyMap())["data"].at(0)["id"].text)
    }

    @Test fun listModelsParsesThinkingLevelsAndRejectsNoThinkingSuffix() {
        fun row(id: String, capabilities: List<Int>, thinkingConfig: JsonArray? = null): JsonArray = wire(
            0 to value("models/$id"),
            3 to value(id),
            7 to wireList(value("generateContent")),
            64 to JsonArray(capabilities.map { requireNotNull(value(it)) }),
            71 to thinkingConfig,
        )

        val rows = listOf(
            // Level-based model with unordered duplicate codes including XHIGH (5).
            row("gemini-4-neon", listOf(1, 25, 52), wire(5 to value(3), 6 to wireList(value(5), value(3), value(1), value(4), value(2), value(3)))),
            // Level-based model with subset of levels (even if row[71][3] = 1).
            row("gemini-3-flash-preview", listOf(1, 25, 52), wire(3 to value(1), 5 to value(2), 6 to wireList(value(1), value(2), value(3)))),
            // Model without capability 52 (even with capability 35 and row[71][3] = 1) has no thinking variants.
            row("gemini-2.5-flash", listOf(1, 25, 35), wire(0 to value(0), 1 to value(24_576), 2 to value(0), 3 to value(1))),
            // Unknown model with capability 52 and empty row[71][6] uses safe fallback levels.
            row("gemini-5-preview", listOf(1, 25, 52), wire(5 to value(2), 6 to JsonArray(emptyList()))),
            // Non-thinking model has empty thinkingLevels and variants.
            row("gemma-3-27b-it", listOf(1), wire(3 to value(1))),
            // -latest rolling aliases are excluded from ListModels and catalog merge.
            row("gemini-flash-latest", listOf(1, 25, 52), wire(5 to value(2), 6 to wireList(value(1), value(2), value(3)))),
        )
        val parsed = Catalog.parse(")]}'\n" + wireList(JsonArray(rows)).toString()).associateBy { it.name }
        kotlin.test.assertNull(parsed["gemini-flash-latest"])

        val neon = assertNotNull(parsed["gemini-4-neon"])
        assertEquals(listOf("MINIMAL", "LOW", "MEDIUM", "HIGH", "XHIGH"), neon.thinkingLevels)
        assertEquals(listOf("-minimal", "-low", "-medium", "-high", "-xhigh"), neon.supportedThinkingVariants().map { it.first })
        assertTrue(neon.supportsThinkingVariant("XHIGH"))

        val flash3 = assertNotNull(parsed["gemini-3-flash-preview"])
        assertEquals(listOf("LOW", "MEDIUM", "HIGH"), flash3.thinkingLevels)
        assertEquals(listOf("-low", "-medium", "-high"), flash3.supportedThinkingVariants().map { it.first })
        assertFalse(flash3.supportsThinkingVariant("MINIMAL"))

        val flash25 = assertNotNull(parsed["gemini-2.5-flash"])
        assertEquals(emptyList(), flash25.thinkingLevels)
        assertTrue(flash25.supportedThinkingVariants().isEmpty())
        assertFalse(flash25.supportsThinkingVariant("LOW"))

        val fallback = assertNotNull(parsed["gemini-5-preview"])
        assertEquals(listOf("LOW", "MEDIUM", "HIGH"), fallback.thinkingLevels)

        val gemma = assertNotNull(parsed["gemma-3-27b-it"])
        assertEquals(emptyList(), gemma.thinkingLevels)
        assertTrue(gemma.supportedThinkingVariants().isEmpty())

        val catalog = Catalog.merge(listOf(Account(signedIn = true, models = parsed.values.toList())))
        assertNotNull(catalog.resolve("pg-gemini-4-neon-xhigh"))
        assertNull(catalog.resolve("pg-gemini-4-neon-nothinking"))
        assertNull(catalog.resolve("pg-gemini-3-flash-preview-minimal"))
        assertNull(catalog.resolve("pg-gemini-3-flash-preview-nothinking"))
        assertNull(catalog.resolve("pg-gemini-2.5-flash-nothinking"))
        assertNull(catalog.resolve("pg-gemini-2.5-flash-low"))
        assertNull(catalog.resolve("pg-gemma-3-27b-it-nothinking"))

        val staleAccount = Account(id = "stale-acc", enabled = true, signedIn = true, tier = AccountTier.FREE, models = listOf(CatalogModel("gemini-pro-latest")))
        val staleLatestCatalog = Catalog.merge(listOf(staleAccount))
        assertTrue(staleLatestCatalog.usesDefaults)
        assertNull(staleLatestCatalog.resolve("pg-gemini-pro-latest"))
        assertNotNull(staleLatestCatalog.resolve("pg-gemini-3.8-flash"))
        val staleState = GatewayState(GatewayPreferences(accounts = listOf(staleAccount))) {}
        assertEquals(listOf("stale-acc"), staleState.candidates(staleLatestCatalog, "gemini-3.8-flash").map { it.id })
    }

    @Test fun requestConversionUsesRealCatalogThinkingLevelsForUnknownAndRestrictedModels() {
        val nova = CatalogModel("gemini-5-nova", thinkingLevels = listOf("LOW", "HIGH", "XHIGH"))
        val restrictedNeon = CatalogModel("gemini-4-neon", thinkingLevels = listOf("LOW", "MEDIUM", "HIGH"))
        val catalog = Catalog.merge(listOf(Account(signedIn = true, models = listOf(nova, restrictedNeon))))

        assertNull(catalog.resolve("pg-gemini-5-nova-minimal"))
        assertNull(catalog.resolve("pg-gemini-5-nova-nothinking"))
        val novaBase = assertNotNull(catalog.resolve("pg-gemini-5-nova"))
        val novaXHigh = assertNotNull(catalog.resolve("pg-gemini-5-nova-xhigh"))
        assertEquals("XHIGH", novaXHigh.thinking)

        val request = parseJson("""{"messages":[{"role":"user","content":"test"}],"reasoning_effort":"xhigh"}""") as JsonObject
        val novaGemini = RequestConversion.gemini(ApiProtocol.OPENAI, request, novaBase, ThoughtSignatures())
        assertEquals("XHIGH", novaGemini["generationConfig"]["thinkingConfig"]["thinkingLevel"].text)
        assertEquals(6, WireEncoder.encode(novaGemini, novaBase.model.name).at(3).at(16).at(3).integer)

        assertNull(catalog.resolve("pg-gemini-4-neon-xhigh"))
        assertNull(catalog.resolve("pg-gemini-4-neon-minimal"))
        val neonBase = assertNotNull(catalog.resolve("pg-gemini-4-neon"))
        val neonGemini = RequestConversion.gemini(ApiProtocol.OPENAI, request, neonBase, ThoughtSignatures())
        assertEquals("HIGH", neonGemini["generationConfig"]["thinkingConfig"]["thinkingLevel"].text)
    }

    @Test fun cookieImportKeepsScopeAndFiltersExpiredValues() {
        val cookies = CookieImport.parse("""{"cookies":[
            {"name":"SAPISID","value":"fixture-live","domain":".google.com","httpOnly":true,"expires":-1},
            {"name":"SID","value":"expired","domain":".google.com","expires":0},
            {"name":"HSID","value":"unrelated","domain":".notgoogle.com"},
            {"name":"SSID","value":"","domain":".google.com"}
        ]}""", 1000)
        assertEquals(listOf("SAPISID"), cookies.map { it.name })
        assertContains(cookies.single().setCookieHeader(), "HttpOnly")
        assertContains(cookies.single().setCookieHeader(), "Domain=.google.com")
        assertFailsWith<IllegalArgumentException> { CookieImport.parse("SID=expired") }
    }

    @Test fun secretRedactionCoversRepeatedCredentialsAndJsonHeaders() {
        val input = "SAPISID=fixtureA; SID=fixtureB; SID=fixtureC\n{\"authorization\":\"Bearer fixtureD\"} https://example.com?key=fixtureE"
        val output = DiagnosticRedaction.sanitize(input)
        assertFalse("fixture" in output)
        assertEquals(5, Regex("<redacted>").findAll(output).count())

        val truncatedCookieJson = "[\n    {\n        \"name\": \"SAPISID\",\n        \"value\": \"Ywib6G09wKgsuOaT/AEkL0kk2J1] 检测到等级：Pro"
        val sanitizedJson = DiagnosticRedaction.sanitize(truncatedCookieJson)
        assertFalse("Ywib6G09wKgsuOaT" in sanitizedJson)
        assertEquals(sanitizedJson, DiagnosticRedaction.sanitize(sanitizedJson))

        val reversedCookieJson = """{"value":"secret]with}brackets","name":"__Secure-1PSIDRTS"}"""
        val sanitizedReversed = DiagnosticRedaction.sanitize(reversedCookieJson)
        assertEquals("""{"value":"<redacted>","name":"__Secure-1PSIDRTS"}""", sanitizedReversed)
        assertEquals(sanitizedReversed, DiagnosticRedaction.sanitize(sanitizedReversed))

        val rtsForwardJson = """{"name":"__Secure-3PSIDRTS","value":"a]b}c"}"""
        val sanitizedRts = DiagnosticRedaction.sanitize(rtsForwardJson)
        assertEquals("""{"name":"__Secure-3PSIDRTS","value":"<redacted>"}""", sanitizedRts)
        assertEquals(sanitizedRts, DiagnosticRedaction.sanitize(sanitizedRts))

        val alphabeticalCookieJson = """[{"domain":".google.com","expirationDate":1800000000,"hostOnly":false,"httpOnly":true,"value":"very-long-secret-value","name":"SAPISID"}]"""
        assertTrue(DiagnosticRedaction.looksLikeCookie(truncatedCookieJson))
        assertTrue(DiagnosticRedaction.looksLikeCookie(alphabeticalCookieJson))
        assertTrue(DiagnosticRedaction.looksLikeCookie(alphabeticalCookieJson.take(80)))
        assertTrue(DiagnosticRedaction.looksLikeCookie("__Secure-1PSIDRTS=abc; __Secure-3PSIDRTS=def"))
        assertFalse(DiagnosticRedaction.looksLikeCookie("账号 1"))
        assertFalse(DiagnosticRedaction.looksLikeCookie("my-pro-account"))
    }

    @Test fun browserUserAgentAlignsWebViewClientHintBrandsToChrome() {
        val ua = BrowserUserAgent.fromWebView(
            "Mozilla/5.0 (Linux; Android 14; Pixel 8 Build/AP2A; wv) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/136.0.7103.60 Mobile Safari/537.36",
        )
        assertFalse("; wv" in ua)
        assertFalse("Version/4.0" in ua)

        val aligned = BrowserUserAgent.alignClientHintBrands(
            listOf(
                BrowserUserAgent.ClientHintBrand("Android WebView", "136", "136.0.7103.60"),
                BrowserUserAgent.ClientHintBrand("Chromium", "136", "136.0.7103.60"),
                BrowserUserAgent.ClientHintBrand("Not.A/Brand", "99", "99.0.0.0"),
            ),
            ua,
        )
        assertEquals(
            listOf(
                BrowserUserAgent.ClientHintBrand("Google Chrome", "136", "136.0.7103.60"),
                BrowserUserAgent.ClientHintBrand("Chromium", "136", "136.0.7103.60"),
                BrowserUserAgent.ClientHintBrand("Not.A/Brand", "99", "99.0.0.0"),
            ),
            aligned,
        )

        val synthesized = BrowserUserAgent.alignClientHintBrands(emptyList(), ua)
        assertEquals(listOf("Not;A=Brand", "Chromium", "Google Chrome"), synthesized.map { it.brand })
        assertEquals("136", synthesized.last().majorVersion)
        assertEquals("136.0.7103.60", synthesized.last().fullVersion)
    }

    @Test fun quotaDayUsesPacificDaylightSavingsAndLocalTwentyFourHourTime() {
        val berlin = ZoneId.of("Europe/Berlin")
        assertEquals("今日 09:00", QuotaDay.localRefresh(Instant.parse("2026-07-02T04:00:00Z"), berlin))
        assertEquals("今日 09:00", QuotaDay.localRefresh(Instant.parse("2026-11-20T04:00:00Z"), berlin))
        assertEquals("今日 15:00", QuotaDay.localRefresh(Instant.parse("2026-07-02T04:00:00Z"), ZoneId.of("Asia/Shanghai")))
        assertEquals("今日 16:00", QuotaDay.localRefresh(Instant.parse("2026-11-20T04:00:00Z"), ZoneId.of("Asia/Shanghai")))
        val pitcairn = ZoneId.of("Pacific/Pitcairn")
        assertEquals("后日 00:00", QuotaDay.localRefresh(Instant.parse("2026-11-01T07:30:00Z"), pitcairn))
        assertEquals("明日 00:00", QuotaDay.localRefresh(Instant.parse("2026-11-01T08:00:00Z"), pitcairn))
    }

    @Test fun benefitTierDecodingTreatsOmittedDefaultEnumAndLegacyTierZeroAsFree() {
        assertEquals(AccountTier.FREE, AccountTier.parseBenefitTier("[]"))
        assertEquals(AccountTier.FREE, AccountTier.parseBenefitTier("[null]"))
        assertEquals(AccountTier.FREE, AccountTier.parseBenefitTier(")]}'\n[]"))
        assertEquals(AccountTier.FREE, AccountTier.parseBenefitTier("[0]"))
        assertEquals(AccountTier.PRO, AccountTier.parseBenefitTier("[1]"))
        assertEquals(AccountTier.ULTRA, AccountTier.parseBenefitTier("[2]"))
        assertEquals(AccountTier.FREE, AccountTier.parseBenefitTier("[3]"))
        assertEquals(AccountTier.FREE, AccountTier.fromHeader("TIER0"))
        assertEquals(AccountTier.PRO, AccountTier.fromHeader("TIER1"))
        assertEquals(AccountTier.ULTRA, AccountTier.fromHeader("TIER2"))
        assertEquals(AccountTier.UNKNOWN, AccountTier.parseBenefitTier("[99]"))
        assertEquals(AccountTier.UNKNOWN, AccountTier.parseBenefitTier("{}"))
        assertEquals(AccountTier.UNKNOWN, AccountTier.parseBenefitTier(""))
        val migrated = gatewayJson.decodeFromString<Account>("""{"signedIn":true,"tier":"PLUS"}""")
        assertEquals(AccountTier.FREE, migrated.tier)
    }

    @Test fun dailyTokenLimitWithoutExplicitNumberParsesBothZeroAndOneBasedSlots() {
        val sampleZeroBased = """[,[8,"You exceeded your current quota.\n* Quota exceeded for metric: generativelanguage.googleapis.com/generate_content_tokens_per_model_per_user, model: gemini-3.1-flash-lite, description: Generate content tokens per user per day limit exceeded.\nPlease retry in 11h54m46s.",[["type.googleapis.com/google.internal.alkali.applications.makersuite.v1.GeminiApiErrorDetails",[null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,[[[null,"Generate content tokens per user per day limit exceeded.",null,"generativelanguage.googleapis.com/generate_content_tokens_per_model_per_user","GenerateContentTokensPerProjectPerUserPerModelPerDay",[["model","gemini-3.1-flash-lite"],["location","global"]]]]],null,null,null,["1796198400"]]]]]]"""
        val failure0 = UpstreamFailure(429, sampleZeroBased)
        assertEquals(UpstreamFailureKind.DAILY_LIMIT, failure0.kind)
        val cd0 = failure0.cooldown("gemini-3.1-flash-lite", now = 1_796_155_500_000L)!!
        assertEquals(1_796_198_400_000L, cd0.until)
        assertEquals("日 token 额度已用尽", cd0.reason)

        val sampleOneBased = """[,[8,"Quota exceeded",[["type.googleapis.com/google.internal.alkali.applications.makersuite.v1.GeminiApiErrorDetails",[null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,[[[null,"Generate content tokens per user per day limit exceeded.",null,"generativelanguage.googleapis.com/generate_content_tokens_per_model_per_user",null,[["model","gemini-3.1-flash-lite"],["location","global"]]]]],null,null,null,["1796198400"]]]]]]"""
        val failure1 = UpstreamFailure(429, sampleOneBased)
        assertEquals(UpstreamFailureKind.DAILY_LIMIT, failure1.kind)
        val cd1 = failure1.cooldown("gemini-3.1-flash-lite", now = 1_796_155_500_000L)!!
        assertEquals(1_796_198_400_000L, cd1.until)
        assertEquals("日 token 额度已用尽", cd1.reason)

        val structuredMinute = """[,[8,"Requests per minute limit exceeded.",[["type.googleapis.com/google.internal.alkali.applications.makersuite.v1.GeminiApiErrorDetails",[null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,[[[null,"Requests per minute limit exceeded.",null,"generativelanguage.googleapis.com/generate_requests_per_model_per_user","GenerateRequestsPerProjectPerUserPerModelPerMinute",[["model","gemini-3.1-flash-lite"]],"15"]]]]]]]]"""
        val minuteFailure = UpstreamFailure(429, structuredMinute)
        assertEquals(UpstreamFailureKind.TEMPORARY_LIMIT, minuteFailure.kind)
        assertEquals(null, minuteFailure.cooldown("gemini-3.1-flash-lite"))

        val dualCarbonOnly = """[,[8,"Quota exceeded",[["type.googleapis.com/google.internal.alkali.applications.makersuite.v1.GeminiApiErrorDetails",[null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,[[[null,"Per day limit exceeded.",null,null,"GenerateRequestsPerProjectPerUserPerModelPerDay",[["model","gemini-4-carbon"]]],[null,"Per day limit exceeded.",null,null,"GenerateContentTokensPerProjectPerUserPerModelPerDay",[["model","gemini-4-carbon"]]]]],null,null,null,["1796198400"]]]]]]"""
        val dualFailure = UpstreamFailure(429, dualCarbonOnly)
        assertFalse(dualFailure.hitsDailyRequestLimit("gemini-4-neon"))
        assertFalse(dualFailure.hitsDailyTokenLimit("gemini-4-neon"))
        assertTrue(dualFailure.hitsDailyRequestLimit("gemini-4-carbon"))
        assertTrue(dualFailure.hitsDailyTokenLimit("gemini-4-carbon"))
        val dualCd = dualFailure.cooldown("gemini-4-carbon", now = 1_796_155_500_000L)!!
        assertTrue("日请求" in dualCd.reason && "日 token" in dualCd.reason)

        // Missing model falls back to 60s generic cooldown instead of 6h lock; missing reset time uses 60s cooldown WITH confirmed daily reason
        val nowMs = 1_796_155_500_000L
        val missingModelSample = """[,[8,"Quota exceeded",[["type.googleapis.com/google.internal.alkali.applications.makersuite.v1.GeminiApiErrorDetails",[null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,[[[null,"Per day limit exceeded.",null,null,"GenerateRequestsPerProjectPerUserPerModelPerDay",[]]]],null,null,null,["1796177100"]]]]]]"""
        val noModelCd = UpstreamFailure(429, missingModelSample).cooldown("gemini-4-neon", now = nowMs)!!
        assertEquals(nowMs + 60_000L, noModelCd.until)
        assertFalse("日请求" in noModelCd.reason)

        val missingResetSample = """[,[8,"Quota exceeded",[["type.googleapis.com/google.internal.alkali.applications.makersuite.v1.GeminiApiErrorDetails",[null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,[[[null,"Per day limit exceeded.",null,null,"GenerateRequestsPerProjectPerUserPerModelPerDay",[["model","gemini-4-neon"]]]]]]]]]]"""
        val noResetCd = UpstreamFailure(429, missingResetSample).cooldown("gemini-4-neon", now = nowMs)!!
        assertEquals(nowMs + 60_000L, noResetCd.until)
        assertTrue("日请求" in noResetCd.reason)

        val transientRouting404 = UpstreamFailure(
            404,
            """{"error":{"code":404,"message":"Ambiguous request for service '' and method '/GenerativeService.StreamGenerateContentPerUserQuota'.  Please use fully qualified (unique) service and method names to call this method.","status":"NOT_FOUND"}}""",
        )
        assertEquals(UpstreamFailureKind.HIGH_DEMAND, transientRouting404.kind)
        assertEquals(null, transientRouting404.cooldown("gemma-4-26b-a4b-it", now = nowMs))
        val realModel404 = UpstreamFailure(404, """{"error":{"code":404,"message":"models/gemini-2.5-flash is not found.","status":"NOT_FOUND"}}""")
        assertEquals(UpstreamFailureKind.OTHER, realModel404.kind)
    }

    @Test fun catalogExcludesReloginAccountsAndUnknownThinkingTypeDoesNotFallThrough() {
        val expiredPro = Account(
            id = "expired",
            signedIn = true,
            loginRequired = true,
            tier = AccountTier.PRO,
            models = listOf(CatalogModel("gemini-4-argon", minimumTier = AccountTier.PRO)),
        )
        val healthyFree = Account(
            id = "free",
            signedIn = true,
            tier = AccountTier.FREE,
            models = listOf(
                CatalogModel("gemini-4-argon", minimumTier = AccountTier.PRO),
                CatalogModel("gemini-4-hydrogen", thinkingLevels = listOf("MINIMAL", "LOW", "MEDIUM", "HIGH", "XHIGH")),
            ),
        )
        val merged = Catalog.merge(listOf(expiredPro, healthyFree))
        assertEquals(listOf("pg-gemini-4-hydrogen"), merged.models.map { it.id })

        // Unknown thinking.type does not fall through to reasoning_effort.
        val baseSpec = assertNotNull(merged.resolve("pg-gemini-4-hydrogen"))
        val unknownType = parseJson(
            """{"messages":[{"role":"user","content":"hi"}],"thinking":{"type":"custom_future"},"reasoning_effort":"low"}""",
        ) as JsonObject
        val unknownConverted = RequestConversion.gemini(ApiProtocol.OPENAI, unknownType, baseSpec, ThoughtSignatures())
        assertNull(unknownConverted["generationConfig"]["thinkingConfig"]["thinkingLevel"].present)
    }

    @Test fun traceTracksStreamTtftAndDeduplicatedToolCountsAndEvents() = runBlocking {
        val frame1 = wire(
            1 to wireList(wire(0 to wireList(value("https://a.example"), value("A")))),
            2 to wireList(wire(0 to wireList(value(0), value(0), value(5), value("hello")), 1 to wireList(value(0)))),
        )
        val dir = Files.createTempDirectory("trace-parity-test").toFile()
        try {
            val store = InvocationStore(dir) { GatewayConfig() }
            var nowMs = 20L
            val trace = InvocationTrace(store, InvocationRecord(delivery = Delivery.SSE.label)) { nowMs }
            // Signature-only empty chunk must not trigger TTFT prematurely.
            trace.observe(GenerationChunk(parts = listOf(objectOf("thoughtSignature" to value("sig-1")))))
            assertNull(trace.record.ttftMs)

            nowMs = 50L
            val toolChunk = GenerationChunk(
                parts = listOf(
                    objectOf("functionCall" to objectOf("name" to value("search"), "id" to value("call-1"))),
                    objectOf("functionCall" to objectOf("name" to value("search"), "id" to value("call-2"))),
                    objectOf("functionCall" to objectOf("name" to value("search"), "id" to value("call-1"))),
                ),
                grounding = frame1,
            )
            trace.observe(toolChunk)
            assertEquals(50L, trace.record.ttftMs)
            assertEquals(listOf("search"), trace.record.tools)
            assertEquals(2, trace.record.toolCallCount)
            assertEquals(1, trace.record.groundingSources)
            assertTrue(trace.record.events.any { it.title == "收到首包" })
            assertEquals(2, trace.record.events.count { it.title == "工具调用" })
            assertTrue(trace.record.events.any { it.title == "搜索来源" })

            // Streaming OpenAI with capture=false preserves signed boundaries across multiple visible text segments.
            val spec = ModelSpec("pg-gemini-4-neon", CatalogModel("gemini-4-neon"))
            val conversion = ResponseConversion(
                protocol = ApiProtocol.OPENAI,
                spec = spec,
                stream = true,
                includeUsage = false,
                includeGrounding = true,
                capture = false,
                signatures = ThoughtSignatures(),
            )
            val emitted = mutableListOf<JsonElement>()
            conversion.accept(
                GenerationChunk(
                    parts = listOf(
                        objectOf("text" to value("x".repeat(3_000_000)), "thought" to value(true), "thoughtSignature" to value("s".repeat(50_000))),
                    ),
                ),
            ) { emitted += it.body }
            conversion.accept(
                GenerationChunk(
                    parts = listOf(
                        objectOf("text" to value("First. "), "thoughtSignature" to value("s".repeat(50_000))),
                    ),
                ),
            ) { emitted += it.body }
            val twoPartGrounding = wire(
                1 to wireList(wire(0 to wireList(value("https://cite.example"), value("Cite")))),
                // partIndex = 2: [0]=thought, [1]="First. ", [2]="Second cited."
                2 to wireList(wire(0 to wireList(value(2), value(7), value(12), value("cited")), 1 to wireList(value(0)))),
            )
            conversion.accept(
                GenerationChunk(
                    parts = listOf(
                        objectOf("text" to value("Second cited."), "thoughtSignature" to value("s".repeat(50_000))),
                    ),
                    finish = "STOP",
                    grounding = twoPartGrounding,
                ),
            ) { emitted += it.body }
            conversion.finish { emitted += it.body }
            val annotationChunks = emitted.mapNotNull { chunk ->
                chunk["choices"].at(0)["delta"]["annotations"] as? JsonArray
            }
            assertEquals(1, annotationChunks.size)
            val cite = annotationChunks.single().single()["url_citation"]
            assertEquals("https://cite.example", cite["url"].text)
            assertEquals(14, cite["start_index"].integer)
            assertEquals(19, cite["end_index"].integer)

            store.finish(
                InvocationRecord(
                    id = "hist-1",
                    accountId = "old-acc",
                    accountLabel = "旧账号",
                    upstreamModel = "gemini-custom-old",
                    status = InvocationStatus.SUCCESS,
                ),
            )
            val histOpts1 = store.historicalFilterOptions()
            assertEquals("旧账号", histOpts1.accountLabels["old-acc"])
            assertTrue("gemini-custom-old" in histOpts1.models)

            // Incremental O(1) cache update on finish() updates renamed label & adds new model, and clearCompleted() resets cache.
            store.finish(
                InvocationRecord(
                    id = "hist-2",
                    accountId = "old-acc",
                    accountLabel = "新名称",
                    upstreamModel = "gemini-custom-new",
                    status = InvocationStatus.SUCCESS,
                ),
            )
            val histOpts2 = store.historicalFilterOptions()
            assertEquals("新名称", histOpts2.accountLabels["old-acc"])
            assertTrue("gemini-custom-old" in histOpts2.models)
            assertTrue("gemini-custom-new" in histOpts2.models)
            store.clearCompleted()
            assertTrue(store.historicalFilterOptions().models.isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun bareWordToolResultsRemainQuotedStringsInUpstreamWirePayload() {
        val modelSpec = ModelSpec("pg-gemini-4-argon-low", model("gemini-4-argon"), "LOW")
        val signatures = ThoughtSignatures()
        for (plain in listOf("连通成功！", "OK", "NaN", "Infinity", "0123", "[bare]", "{\"k\":bare}", ")]}'\n{\"a\":1}")) {
            val raw = parseJson(
                """{"model":"pg-gemini-4-argon-low","messages":[
                    {"role":"user","content":"hi"},
                    {"role":"assistant","tool_calls":[{"id":"call_1","type":"function","function":{"name":"reply","arguments":"{\"x\":1}"}}]},
                    {"role":"tool","tool_call_id":"call_1","name":"reply","content":${value(plain)}}
                ]}""",
            ) as JsonObject
            val gemini = RequestConversion.gemini(ApiProtocol.OPENAI, raw, modelSpec, signatures)
            val wireText = WireEncoder.encode(gemini, "gemini-4-argon").toString()
            val reparsed = parseStrictJsonOrNull(wireText)
            assertNotNull(reparsed, "Upstream wire body must remain strict RFC-8259 JSON for tool content: $plain")
            val resultSlot = gemini["contents"].at(2)["parts"].at(0)["functionResponse"]["response"]["result"] as JsonPrimitive
            assertTrue(resultSlot.isString, "Plain tool content must stay a JSON string: $plain")
            assertEquals(plain, resultSlot.content)
        }

        // Valid JSON object / primitive tool outputs still decode structurally.
        val structuredRaw = parseJson(
            """{"model":"pg-gemini-4-argon-low","messages":[
                {"role":"user","content":"hi"},
                {"role":"assistant","tool_calls":[{"id":"call_2","type":"function","function":{"name":"reply","arguments":"{\"x\":1}"}}]},
                {"role":"tool","tool_call_id":"call_2","name":"reply","content":"{\"status\":\"ok\",\"count\":3}"},
                {"role":"tool","tool_call_id":"call_3","name":"reply","content":"42"},
                {"role":"tool","tool_call_id":"call_4","name":"reply","content":"true"}
            ]}""",
        ) as JsonObject
        val structuredGemini = RequestConversion.gemini(ApiProtocol.OPENAI, structuredRaw, modelSpec, signatures)
        val parts = structuredGemini["contents"].at(2)["parts"].items
        assertEquals("ok", parts[0]["functionResponse"]["response"]["status"].text)
        assertEquals(3, parts[0]["functionResponse"]["response"]["count"].integer)
        assertEquals(42, parts[1]["functionResponse"]["response"]["result"].integer)
        assertEquals(true, parts[2]["functionResponse"]["response"]["result"].boolean)
        assertNotNull(parseStrictJsonOrNull(WireEncoder.encode(structuredGemini, "gemini-4-argon").toString()))
    }

    @Test fun contentDigestMatchesOfficialPartSelection() {
        assertEquals(shaHex("SHA-256", ""), WireEncoder.contentDigest(JsonArray(emptyList())))
        val body = parseJson(
            """{"contents":[
                {"role":"user","parts":[
                    {"text":"hello"},
                    {"inlineData":{"mimeType":"image/png","data":"AQID"}},
                    {"fileData":{"mimeType":"drive-doc-id","fileUri":"https://example.invalid/doc"}}
                ]},
                {"role":"model","parts":[
                    {"executableCode":{"language":"PYTHON","code":"print(1)"}},
                    {"codeExecutionResult":{"outcome":"OUTCOME_OK","output":"1"}},
                    {"functionCall":{"name":"ping","args":{}}},
                    {"text":"done"}
                ]}
            ]}""",
        ) as JsonObject
        val wire = WireEncoder.encode(body, "gemini-4-neon")
        assertEquals(shaHex("SHA-256", "hello AQID drive-doc-id    done"), WireEncoder.contentDigest(wire))
    }

    @Test fun emptyAndShortUsageArraysDecodeWithoutIndexOutOfBounds() = runBlocking {
        assertNull(Usage.decode(JsonArray(emptyList())))
        assertNull(Usage.decode(parseJson("[null,null]")))
        val partial = assertNotNull(Usage.decode(parseJson("[null,null,null,null,null,null,null,7]")))
        assertEquals(7L, partial.tools)
        assertEquals(7L, partial.total)

        val firstFrame = wire(
            0 to wireList(wire(0 to wireList(wireList(wire(1 to value("hello"))), value("model")))),
            2 to JsonArray(emptyList()),
        )
        val secondFrame = wire(
            0 to wireList(wire(0 to wireList(wireList(wire(1 to value(" world"))), value("model")), 1 to value(1))),
            2 to wireList(null, null),
        )
        val chunks = mutableListOf<GenerationChunk>()
        WireDecoder().consume(batch(firstFrame, secondFrame).byteInputStream()) { chunks.add(it) }
        assertEquals(2, chunks.size)
        assertNull(chunks[0].usage)
        assertNull(chunks[1].usage)
        assertEquals("STOP", chunks[1].finish)
    }

    @Test fun midStreamAndEnvelopeRpcStatusTrailersDecodeAsUpstreamFailure() = runBlocking {
        val midStreamPayload = """[[[[[[[[null,"**Analyzing User Input**\n",null,null,null,null,null,null,null,null,null,null,1]],"model"]]],null,[263249,null,263484,null,[[1,263249]],null,null,null,null,235],null,null,null,null,"v1_test"],[[[[[[null,"**Processing**\n",null,null,null,null,null,null,null,null,null,null,1]],"model"]]],null,[263249,null,263702,null,[[1,263249]],null,null,null,null,453],null,null,null,null,"v1_test"]],[14,"This model is currently experiencing high demand. Spikes in demand are usually temporary. Please try again later.",[["type.googleapis.com/google.internal.alkali.applications.makersuite.v1.GeminiApiErrorDetails"]]]]"""
        val seen = mutableListOf<GenerationChunk>()
        val midError = assertFailsWith<UpstreamFailure> {
            WireDecoder().consume(midStreamPayload.byteInputStream()) { seen.add(it) }
        }
        assertEquals(2, seen.size)
        assertEquals(503, midError.status)
        assertEquals("UNAVAILABLE", midError.rpcStatus)
        assertEquals(UpstreamFailureKind.HIGH_DEMAND, midError.kind)
        assertNull(midError.cooldown("gemini-4-neon"))
        assertContains(midError.message.orEmpty(), "high demand")

        for (envelope in listOf(
            """[[],[14,"This model is currently experiencing high demand. Please try again later.",[]]]""",
            """[null,[14,"This model is currently experiencing high demand. Please try again later.",[]]]""",
            """[,[14,"This model is currently experiencing high demand. Please try again later.",[]]]""",
            """)]}'
[14,"This model is currently experiencing high demand. Please try again later.",[]]""",
        )) {
            val err = assertFailsWith<UpstreamFailure> {
                WireDecoder().consume(envelope.byteInputStream()) {}
            }
            assertEquals(503, err.status)
            assertEquals("UNAVAILABLE", err.rpcStatus)
            assertEquals(UpstreamFailureKind.HIGH_DEMAND, err.kind)
        }

        val badStream = assertFailsWith<GatewayFailure> {
            WireDecoder().consume("""[["not-an-error"]]""".byteInputStream()) {}
        }
        assertEquals(502, badStream.status)
        assertContains(badStream.message.orEmpty(), "无效的 MakerSuite 数据流")
    }

    @Test fun sanitizesLoneSurrogatesInJsonStringsWithoutCorruptingValidPairsOrEscapes() {
        val raw = """{"low":"hi \ude08","high":"hi \ud83d","pair":"hi \ud83d\ude08","doubleHigh":"a \ud83d\ud83d\ude08","reversed":"\ude08\ud83d","escapedBackslash":"\\ude08","escapedPlusLone":"\\\ude08","key\ude08":"ok"}"""
        val parsed = assertNotNull(parseStrictJsonOrNull(raw) as? JsonObject)
        assertEquals("hi \uFFFD", parsed["low"].text)
        assertEquals("hi \uFFFD", parsed["high"].text)
        assertEquals("hi \uD83D\uDE08", parsed["pair"].text)
        assertEquals("a \uFFFD\uD83D\uDE08", parsed["doubleHigh"].text)
        assertEquals("\uFFFD\uFFFD", parsed["reversed"].text)
        assertEquals("\\ude08", parsed["escapedBackslash"].text)
        assertEquals("\\\uFFFD", parsed["escapedPlusLone"].text)
        assertEquals("ok", parsed["key\uFFFD"].text)

        // Upstream MakerSuite chunk parsed through parseJson() also sanitizes lone surrogates.
        val upstreamChunk = batch(frame("PLACEHOLDER", 1)).replace("PLACEHOLDER", """stream \ude08 ok""")
        val upstreamDecoded = mutableListOf<GenerationChunk>()
        runBlocking {
            WireDecoder().consume(upstreamChunk.byteInputStream()) { upstreamDecoded.add(it) }
        }
        assertEquals(1, upstreamDecoded.size)
        assertEquals("stream \uFFFD ok", upstreamDecoded[0].parts.first()["text"].text)

        // Nesting depth guard blocks excessively deep arrays/objects before recursive parser can stack-overflow,
        // while allowing strings containing many literal brackets and nesting up to MAX_JSON_NESTING_DEPTH.
        val atLimit = "[".repeat(MAX_JSON_NESTING_DEPTH) + "\"ok \\ude08\"" + "]".repeat(MAX_JSON_NESTING_DEPTH)
        assertFalse(exceedsJsonNestingDepth(atLimit))
        assertNotNull(parseStrictJsonOrNull(atLimit))
        val overLimit = "[".repeat(MAX_JSON_NESTING_DEPTH + 1) + "1" + "]".repeat(MAX_JSON_NESTING_DEPTH + 1)
        assertTrue(exceedsJsonNestingDepth(overLimit))
        assertNull(parseStrictJsonOrNull(overLimit))
        val deepArrRaw = "[".repeat(5_000) + "1" + "]".repeat(5_000)
        assertNull(parseStrictJsonOrNull(deepArrRaw))
        val bracketsInsideString = "{\"s\":\"${"[".repeat(1_000)}\\\"[[[\"}"
        assertFalse(exceedsJsonNestingDepth(bracketsInsideString))
        assertNotNull(parseStrictJsonOrNull(bracketsInsideString))

        // Iterative sanitizer handles 5,000-level deep objects and arrays without StackOverflowError.
        val depth = 5_000
        var deepObj: JsonElement = JsonPrimitive("deep \uDE08")
        repeat(depth) { deepObj = JsonObject(mapOf("a" to deepObj)) }
        var currentObj = sanitizeJsonLoneSurrogates(deepObj)
        repeat(depth) {
            currentObj = (currentObj as JsonObject).getValue("a")
        }
        assertEquals("deep \uFFFD", currentObj.text)

        var deepArr: JsonElement = JsonPrimitive("arr \uDE08")
        repeat(depth) { deepArr = JsonArray(listOf(deepArr)) }
        var currentArr = sanitizeJsonLoneSurrogates(deepArr)
        repeat(depth) {
            currentArr = (currentArr as JsonArray).first()
        }
        assertEquals("arr \uFFFD", currentArr.text)
    }

    private fun model(name: String, continuationLimit: Long? = null) = CatalogModel(name, outputLimit = 32_768, continuationLimit = continuationLimit)
}

internal fun frame(text: String?, finish: Int?, usage: Usage? = null, checkpoint: String? = null, generation: Int = 1): JsonArray {
    val content = text?.let { wireList(wireList(wire(1 to value(it))), value("model")) }
    return wire(0 to wireList(wire(0 to content, 1 to value(finish), 8 to value(checkpoint))),
        2 to usage?.let { wire(0 to value(it.input), 1 to value(it.output), 2 to value(it.total), 3 to value(it.cached), 7 to value(it.tools), 9 to value(it.thoughts)) },
        4 to wire(1 to value(generation)), 7 to value("fixture-response"))
}

internal fun batch(vararg frames: JsonArray) = ")]}'\n" + wireList(JsonArray(frames.toList())).toString()
