package com.gggateway.windows.signing

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class LazyWindowsSignerChannelTest {
    @Test fun statusOnlyStartupAndClosingNeverLaunchASigner() {
        var launches = 0
        val channel = LazyWindowsSignerChannel { launches++; error("unexpected launch") }
        assertEquals(0, launches)
        channel.abandon(123)
        channel.close()
        channel.close()
        assertFailsWith<WindowsSignerProtocolException> { channel.nextRequestId() }
        assertEquals(0, launches)
    }

    @Test fun failedLaunchIsRedactedAndCannotAutomaticallyRestart() {
        var launches = 0
        val channel = LazyWindowsSignerChannel { launches++; error("synthetic-private-launch-material") }
        val failure = assertFailsWith<WindowsSignerProtocolException> { channel.nextRequestId() }
        assertFalse(failure.stackTraceToString().contains("synthetic-private-launch-material"))
        repeat(3) { assertFailsWith<WindowsSignerProtocolException> { channel.nextRequestId() } }
        channel.close()
        assertEquals(1, launches)
    }
}
