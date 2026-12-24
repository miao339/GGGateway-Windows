package com.gggateway.windows

import java.awt.HeadlessException
import java.io.IOException
import java.net.URI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class CandidateMainTest {
    @Test fun portableDoubleClickAndNoBrowserHaveDistinctModes() {
        assertEquals(CandidateMode.OPEN_BROWSER, candidateMode(arrayOf("--serve", "--open-browser")))
        assertEquals(CandidateMode.SERVE, candidateMode(arrayOf("--serve")))
    }

    @Test fun existingLaunchFormsRemainValid() {
        assertEquals(CandidateMode.CHECK, candidateMode(emptyArray()))
        assertEquals(CandidateMode.CHECK, candidateMode(arrayOf("--check")))
        assertEquals(CandidateMode.PRODUCTION, candidateMode(arrayOf("--serve", "--production")))
        assertEquals(CandidateMode.DATA_DIR, candidateMode(arrayOf("--serve", "--data-dir", "测试 目录")))
    }

    @Test fun unknownOrCombinedOptionsAreRejectedBeforeStartup() {
        for (args in listOf(
            arrayOf("--open-browser"),
            arrayOf("--serve", "--no-browser"),
            arrayOf("--serve", "--data-dir"),
            arrayOf("--serve", "--unknown"),
            arrayOf("--serve", "--production", "--open-browser"),
            arrayOf("--serve", "--open-browser", "--open-browser"),
            arrayOf("--check", "--open-browser"),
            arrayOf("--serve", "--open-browser", "https://example.invalid"),
        )) {
            val error = assertFailsWith<IllegalArgumentException> { candidateMode(args) }
            assertTrue("--open-browser" in error.message.orEmpty())
        }
    }

    @Test fun defaultPortableLaunchOpensOnlyTheBoundLoopbackAddressOnce() {
        val opened = mutableListOf<URI>()
        val messages = mutableListOf<String>()
        val mode = candidateMode(arrayOf("--serve", "--open-browser"))
        announceGateway(2333, mode, { opened += it }, { messages += it })
        assertEquals(listOf(URI.create("http://127.0.0.1:2333/")), opened)
        assertEquals(listOf("GGGateway Windows: http://127.0.0.1:2333/"), messages)
    }

    @Test fun otherServerModesNeverLaunchABrowser() {
        for (mode in listOf(CandidateMode.SERVE, CandidateMode.PRODUCTION, CandidateMode.DATA_DIR)) {
            var attempts = 0
            announceGateway(3456, mode, { attempts++ }, {})
            assertEquals(0, attempts)
        }
    }

    @Test fun browserFailurePrintsTheActualAddressWithoutAbortingStartup() {
        for (failure in listOf(HeadlessException(), IOException("mock browser failed"))) {
            val messages = mutableListOf<String>()
            announceGateway(3456, CandidateMode.OPEN_BROWSER, { throw failure }, { messages += it })
            assertEquals(
                listOf("GGGateway Windows: http://127.0.0.1:3456/", "请在浏览器打开 http://127.0.0.1:3456/"),
                messages,
            )
        }
    }
}
