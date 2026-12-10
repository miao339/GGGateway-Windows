package com.gggateway.windows.signing

import com.gggateway.gateway.Account
import com.gggateway.gateway.AccountSigner
import com.gggateway.gateway.SignedRequest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive

/** Request data is passed at each actual candidate's signing boundary, never in shared state. */
internal interface RequestAwareAccountSigner : AccountSigner {
    suspend fun signForRequest(
        account: Account,
        upstreamModel: String,
        wire: JsonArray,
        digest: String,
        reload: Boolean,
        promptSample: String,
    ): SignedRequest
}

internal class RequestAwareWindowsSigner(
    private val delegate: WindowsSignerBridge,
) : AccountSigner by delegate, RequestAwareAccountSigner {
    override suspend fun signForRequest(
        account: Account,
        upstreamModel: String,
        wire: JsonArray,
        digest: String,
        reload: Boolean,
        promptSample: String,
    ): SignedRequest {
        val encodedModel = (wire.getOrNull(0) as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (upstreamModel.isBlank() || encodedModel != "models/$upstreamModel") {
            throw WindowsSignerProtocolException("Signing model does not match the encoded request")
        }
        // Go expects [[parts, role], ...], which is CONTENTS (slot 1), not the entire RPC body.
        val contents = wire.getOrNull(1) as? JsonArray
            ?: throw WindowsSignerProtocolException("Encoded request contents are unavailable")
        return withContext(WindowsSigningScope(account.id, account.revision, upstreamModel, contents)) {
            delegate.sign(account, digest, reload, promptSample)
        }
    }
}
