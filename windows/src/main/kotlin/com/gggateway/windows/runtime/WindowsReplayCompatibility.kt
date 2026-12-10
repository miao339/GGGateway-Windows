package com.gggateway.windows.runtime

import com.gggateway.gateway.*
import kotlinx.serialization.json.JsonObject

/** Return-format checks shared by one-shot and exact-ticket replay; prompts are deliberately unbound. */
internal fun requireWindowsReplayRequestCompatible(saved: JsonObject, request: JsonObject) {
    for (field in listOf("tools", "tool_choice", "functions", "function_call", "parallel_tool_calls", "response_format", "json_schema"))
        if (saved[field] != request[field])
            throw GatewayFailure(409, "工具或 JSON 返回协议已改变，不能回放该结果；没有请求上游。")
    if ((saved["toolConfig"].present ?: saved["tool_config"].present) !=
        (request["toolConfig"].present ?: request["tool_config"].present))
        throw GatewayFailure(409, "工具调用方式已改变，不能回放该结果；没有请求上游。")
    val savedGeneration = saved["generationConfig"].present ?: saved["generation_config"].present
    val generation = request["generationConfig"].present ?: request["generation_config"].present
    for ((camel, snake) in listOf("responseMimeType" to "response_mime_type",
        "responseSchema" to "response_schema", "responseJsonSchema" to "response_json_schema"))
        if ((savedGeneration[camel].present ?: savedGeneration[snake].present) !=
            (generation[camel].present ?: generation[snake].present))
            throw GatewayFailure(409, "原生 JSON 返回协议已改变，不能回放该结果；没有请求上游。")
}
