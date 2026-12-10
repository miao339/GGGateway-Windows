"""Create a review-only patch; never writes into the supplied SillyTavern root."""
from __future__ import annotations

import argparse
import difflib
import hashlib
import json
from pathlib import Path

HERE = Path(__file__).resolve().parent
FILES = ("public/script.js", "public/scripts/openai.js", "public/scripts/st-context.js")
REFERENCES = ("src/endpoints/backends/chat-completions.js", "src/util.js", "src/prompt-converters.js")


def replace(source: str, before: str, after: str, count: int = 1) -> str:
    if source.count(before) != count:
        raise ValueError("Pinned source anchor mismatch; stop without applying")
    return source.replace(before, after)


def patched(relative: str, source: str) -> str:
    if relative == "public/script.js":
        source = replace(source,
            " * @property {number} [depth] Recursion depth for the generation. Used to prevent infinite loops in tool calls.",
            " * @property {number} [depth] Recursion depth for the generation. Used to prevent infinite loops in tool calls.\n"
            " * @property {function({request: object, signal: AbortSignal, depth: number}): Promise<Response>} [responseProvider] Request-local response transport; never falls back to a live fetch.")
        source = replace(source,
            "jsonSchema = null, depth = 0 } = {}, dryRun = false) {\n    console.log('Generate entered');",
            "jsonSchema = null, depth = 0, responseProvider = null } = {}, dryRun = false) {\n"
            "    if (responseProvider !== null) {\n"
            "        if (typeof responseProvider !== 'function' || dryRun || selected_group || main_api !== 'openai'\n"
            "            || oai_settings.chat_completion_source !== chat_completion_sources.CUSTOM\n"
            "            || !Number.isInteger(depth) || depth < 0\n"
            "            || !['normal', 'regenerate', 'continue'].includes(type) || (type === 'continue' && depth === 0)) {\n"
            "            throw new Error('Request-local replay does not support this generation context');\n"
            "        }\n"
            "        if (depth === 0 && isGenerating()) throw new Error('A foreground generation is already running');\n"
            "    }\n"
            "    const providerChat = responseProvider ? [getCurrentChatId(), characters[this_chid]?.avatar] : null;\n"
            "    const checkProviderContext = () => {\n"
            "        if (providerChat && (selected_group || main_api !== 'openai'\n"
            "            || oai_settings.chat_completion_source !== chat_completion_sources.CUSTOM\n"
            "            || providerChat[0] !== getCurrentChatId() || providerChat[1] !== characters[this_chid]?.avatar)) {\n"
            "            throw new Error('Request-local replay context changed');\n"
            "        }\n"
            "    };\n"
            "    console.log('Generate entered');")
        source = replace(source,
            "        // Hide swipes if not in a dry run.\n        hideSwipeButtons();",
            "        checkProviderContext();\n\n        // Hide swipes if not in a dry run.\n        hideSwipeButtons();")
        source = replace(source, "    async function finishGenerating() {", "    async function finishGenerating() {\n        checkProviderContext();")
        source = replace(source,
            "sendStreamingRequest(type, generate_data, { jsonSchema })",
            "sendStreamingRequest(type, generate_data, { jsonSchema, responseProvider, depth })")
        source = replace(source,
            "sendGenerationRequest(type, generate_data, { jsonSchema })",
            "sendGenerationRequest(type, generate_data, { jsonSchema, responseProvider, depth })")
        source = replace(source,
            "quietImage, quietName, depth }, dryRun);",
            "quietImage, quietName, depth, responseProvider }, dryRun);", 2)
        source = replace(source,
            "triggerAutoContinue(messageChunk, isImpersonate);",
            "await triggerAutoContinue(messageChunk, isImpersonate, { responseProvider, depth });", 2)
        source = replace(source,
            "    async function onSuccess(data) {\n        if (!data) return;",
            "    async function onSuccess(data) {\n        checkProviderContext();\n        if (!data) return;")
        source = replace(source,
            "    return finishGenerating().then(onSuccess, onError);",
            "    return responseProvider !== null\n"
            "        ? finishGenerating().then(onSuccess).catch(onError)\n"
            "        : finishGenerating().then(onSuccess, onError);")
        source = replace(source,
            "        if (!isAborted && power_user.auto_swipe && generatedTextFiltered(getMessage)) {\n            is_send_press = false;",
            "        if (!isAborted && power_user.auto_swipe && generatedTextFiltered(getMessage)) {\n"
            "            if (responseProvider) throw new Error('Request-local replay auto-swipe is unsupported');\n"
            "            is_send_press = false;")
        source = replace(source,
            "export function triggerAutoContinue(messageChunk, isImpersonate) {",
            "export function triggerAutoContinue(messageChunk, isImpersonate, { responseProvider = null, depth = 0 } = {}) {")
        source = replace(source,
            "    if (shouldAutoContinue(messageChunk, isImpersonate)) {\n        $('#option_continue').trigger('click');",
            "    if (shouldAutoContinue(messageChunk, isImpersonate)) {\n"
            "        if (responseProvider !== null) return Generate('continue', { responseProvider, depth: depth + 1 });\n"
            "        $('#option_continue').trigger('click');")
        source = replace(source,
            " * @typedef {object} AdditionalRequestOptions\n * @property {JsonSchema} [jsonSchema]",
            " * @typedef {object} AdditionalRequestOptions\n * @property {JsonSchema} [jsonSchema]\n"
            " * @property {Function} [responseProvider] Request-local response provider.\n * @property {number} [depth] Request-local recursion depth.")
        source = replace(source,
            "export async function sendGenerationRequest(type, data, options = {}) {\n    if (main_api === 'openai')",
            "export async function sendGenerationRequest(type, data, options = {}) {\n"
            "    if (options.responseProvider != null && main_api !== 'openai') throw new Error('Request-local replay backend changed');\n"
            "    if (main_api === 'openai')")
        source = replace(source,
            "export async function sendStreamingRequest(type, data, options = {}) {\n    if (abortController?.signal?.aborted)",
            "export async function sendStreamingRequest(type, data, options = {}) {\n"
            "    if (options.responseProvider != null && main_api !== 'openai') throw new Error('Request-local replay backend changed');\n"
            "    if (abortController?.signal?.aborted)")
    elif relative == "public/scripts/openai.js":
        source = replace(source,
            "async function sendOpenAIRequest(type, messages, signal, { jsonSchema = null } = {}) {",
            "async function sendOpenAIRequest(type, messages, signal, { jsonSchema = null, responseProvider = null, depth = 0 } = {}) {\n"
            "    if (responseProvider !== null && (typeof responseProvider !== 'function'\n"
            "        || oai_settings.chat_completion_source !== chat_completion_sources.CUSTOM)) {\n"
            "        throw new Error('Request-local response provider is unavailable for this source');\n"
            "    }")
        source = replace(source,
            "    const response = await fetch(generate_url, {\n        method: 'POST',\n        body: JSON.stringify(generate_data),\n        headers: getRequestHeaders(),\n        signal: signal,\n    });",
            "    // This closure is passed by one Generate call; it is never installed on global fetch or events.\n"
            "    const response = responseProvider !== null\n"
            "        ? await responseProvider({ request: JSON.parse(JSON.stringify(generate_data)), signal, depth })\n"
            "        : await fetch(generate_url, {\n"
            "            method: 'POST',\n"
            "            body: JSON.stringify(generate_data),\n"
            "            headers: getRequestHeaders(),\n"
            "            signal: signal,\n"
            "        });\n"
            "    if (!(response instanceof Response)) throw new Error('Request-local transport returned an invalid response');")
    elif relative == "public/scripts/st-context.js":
        source = replace(source, "    getCurrentChatId,\n    getRequestHeaders,", "    getCurrentChatId,\n    getRequestHeaders,\n    isGenerating,")
        source = replace(source,
            "        generate: Generate,\n        sendStreamingRequest,",
            "        generate: Generate,\n"
            "        isGenerating,\n"
            "        responseProviderCapabilities: Object.freeze({ version: 1, singleChatOnly: true, entryTypes: Object.freeze(['normal', 'regenerate']) }),\n"
            "        sendStreamingRequest,")
    return source


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source-root", required=True)
    parser.add_argument("--write-review-artifacts", action="store_true")
    parser.add_argument("--patched-json", action="store_true")
    args = parser.parse_args()
    root = Path(args.source_root).resolve()
    originals = {relative: (root / relative).read_bytes().replace(b"\r\n", b"\n") for relative in FILES}
    hashes = {relative: hashlib.sha256(raw).hexdigest() for relative, raw in originals.items()}
    reference_hashes = {relative: hashlib.sha256((root / relative).read_bytes().replace(b"\r\n", b"\n")).hexdigest()
                        for relative in REFERENCES}
    expected_path = HERE / "source-hashes.json"
    if expected_path.exists():
        expected = json.loads(expected_path.read_text(encoding="utf-8"))
        if hashes != expected["sha256"]:
            raise SystemExit("Pinned public source hashes differ; stop without applying")
        if expected.get("referenceSha256", reference_hashes) != reference_hashes:
            raise SystemExit("Pinned normalization reference hashes differ; stop without applying")
    elif not args.write_review_artifacts:
        raise SystemExit("Missing source-hashes.json; prepare review artifacts first")
    sources = {relative: raw.decode("utf-8").replace("\r\n", "\n") for relative, raw in originals.items()}
    changes = {relative: patched(relative, source) for relative, source in sources.items()}
    if args.write_review_artifacts:
        manifest = {"sillyTavernVersion": "1.19.1", "commit": "82b64a45c34facbc98ff4b9f33c067d3ccab6a17",
                    "authority": "Public Git source at the pinned commit; SHA-256 with CRLF normalized to LF", "sha256": hashes,
                    "referenceSha256": reference_hashes}
        expected_path.write_text(json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        patch = "".join("".join(difflib.unified_diff(sources[relative].splitlines(keepends=True),
                            changes[relative].splitlines(keepends=True), fromfile="a/" + relative,
                            tofile="b/" + relative)) for relative in FILES)
        (HERE / "sillytavern-1.19.1-response-provider.patch").write_text(patch, encoding="utf-8", newline="\n")
    if args.patched_json:
        print(json.dumps(changes, ensure_ascii=True))
    else:
        print(json.dumps({"verifiedFiles": len(FILES), "liveFilesWritten": 0,
                          "reviewArtifactsWritten": bool(args.write_review_artifacts)}))


if __name__ == "__main__":
    main()
