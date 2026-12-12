package com.gggateway.windows.upstream

import com.gggateway.gateway.ClientDisconnected
import com.gggateway.gateway.LocalChatPeer
import java.util.concurrent.CancellationException
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 「漏走五秒」策略：客户端在开始生成后很短时间内断开，才算取消；
 * 超过五秒再断开只标记为 DETACHED，让生成在后台跑完，结果照常落盘。
 *
 * 这个策略决定了两件用户能感知的事：
 *  1. 点开生成马上关掉页面，不会白烧一次配额；
 *  2. 生成中途关掉页面，回来还能在记录里看到完整结果。
 * 改动这段判断前先看这里的用例。
 */
class LocalChatPeerTest {

    private fun peer(startedAt: Long, clock: () -> Long) = LocalChatPeer(startedAt, clock)

    @Test
    fun disconnectBeforeFiveSecondsCancelsTheGeneration() {
        var now = 0L
        val peer = peer(startedAt = 1_000L, clock = { now })

        peer.beginGeneration()
        now = 5_500L                       // 距开始 4.5 秒，仍在五秒窗口内

        assertFalse(peer.disconnect(), "A disconnect inside the five-second window must not detach")
        assertFalse(peer.detached)
    }

    @Test
    fun disconnectAfterFiveSecondsDetachesSoTheGenerationSurvives() {
        var now = 0L
        val peer = peer(startedAt = 1_000L, clock = { now })

        peer.beginGeneration()
        now = 6_500L                       // 距开始 5.5 秒

        assertTrue(peer.disconnect(), "A disconnect past five seconds must detach")
        assertTrue(peer.detached)
    }

    @Test
    fun theFiveSecondBoundaryIsExclusive() {
        var now = 0L
        val peer = peer(startedAt = 0L, clock = { now })

        peer.beginGeneration()
        now = 5_000L                       // 正好五秒：不满足「大于」，仍算窗口内

        assertFalse(peer.disconnect(), "Exactly five seconds is still inside the window")

        val past = peer(startedAt = 0L, clock = { 5_001L })
        past.beginGeneration()
        assertTrue(past.disconnect(), "One millisecond past five seconds must detach")
    }

    @Test
    fun disconnectBeforeTheGenerationStartsCancelsInsteadOfDetaching() {
        val peer = peer(startedAt = 0L, clock = { 60_000L })

        // 还没进入 GENERATING：无论过了多久都不该被算作「生成已完成，可以脱离」
        assertFalse(peer.disconnect(), "A peer that never started generating must not detach")
    }

    @Test
    fun aDetachedPeerKeepsAcceptingLostWritesUntilItIsCancelled() {
        var now = 0L
        val peer = peer(startedAt = 0L, clock = { now })
        peer.beginGeneration()
        now = 9_000L
        assertTrue(peer.disconnect())

        // 已经脱离时，写失败是预期的（客户端早走了），不该让请求失败。
        assertTrue(peer.acceptsWriteLoss(ClientDisconnected(java.io.IOException("gone"))))
    }

    @Test
    fun aCancelledPeerDoesNotSwallowWriteFailures() {
        val peer = peer(startedAt = 0L, clock = { 0L })
        peer.beginGeneration()
        assertFalse(peer.disconnect(), "Disconnect inside the window cancels")

        // 被取消的请求应当把错误继续抛出去，而不是当成「客户端主动离开」吞掉。
        assertFalse(peer.acceptsWriteLoss(ClientDisconnected(java.io.IOException("gone"))))
    }

    @Test
    fun beginGenerationAfterCancellationIsRejected() {
        val peer = peer(startedAt = 0L, clock = { 0L })
        peer.disconnect()                  // 进入 CANCELLED

        var rejected = false
        try {
            peer.beginGeneration()
        } catch (_: CancellationException) {
            rejected = true
        }
        assertTrue(rejected, "A cancelled peer must refuse to start generating")
    }
}
