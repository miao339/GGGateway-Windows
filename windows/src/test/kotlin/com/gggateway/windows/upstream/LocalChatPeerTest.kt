package com.gggateway.gateway

import kotlinx.coroutines.*
import java.io.IOException
import kotlin.test.*

class LocalChatPeerTest {
    @Test fun exactBoundaryAndFirstDisconnectAreFinal() {
        for (age in listOf(4_999L, 5_000L, 5_001L)) {
            var now = 1_234L
            val peer = LocalChatPeer(now) { now }
            peer.beginGeneration()
            now += age
            assertEquals(age > 5_000L, peer.disconnect())
            now += 60_000L
            assertEquals(age > 5_000L, peer.disconnect())
            assertEquals(age > 5_000L, peer.detached)
        }
    }

    @Test fun noNewGenerationAfterALateCloseDuringPreparation() {
        val peer = LocalChatPeer(0) { 7_500L }
        assertFalse(peer.disconnect())
        assertFailsWith<CancellationException> { peer.beginGeneration() }
    }

    @Test fun timeoutAndShutdownAreNotClientDetachments() = runBlocking {
        val timeout = assertFailsWith<TimeoutCancellationException> {
            withTimeout(0) { error("must time out") }
        }
        val peer = LocalChatPeer(0) { 6_000L }
        peer.beginGeneration()
        assertFalse(peer.acceptsWriteLoss(timeout))
        assertFalse(peer.acceptsWriteLoss(ClientDisconnected(timeout)))
        assertFalse(peer.acceptsWriteLoss(CancellationException("shutdown")))
        assertFalse(peer.acceptsWriteLoss(IOException("synthetic generation failure")))
        assertFalse(peer.detached)
        assertTrue(peer.acceptsWriteLoss(ClientDisconnected(IOException("peer closed"))))
        assertFalse(peer.acceptsWriteLoss(timeout))
    }

    @Test fun generationBelongsToItsRequestEvenAfterDetach() = runBlocking {
        val peer = LocalChatPeer(0) { 6_000L }
        val began = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        val owner = launch {
            peer.beginGeneration()
            try { began.complete(Unit); awaitCancellation() }
            finally { stopped.complete(Unit) }
        }
        began.await()
        assertTrue(peer.disconnect())
        assertTrue(owner.isActive)
        owner.cancelAndJoin()
        assertTrue(stopped.isCompleted)
    }
}
