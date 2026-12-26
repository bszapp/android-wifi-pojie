package io.github.bszapp.wifitoolbox.service.hashcat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HashcatOutputParserTest {
    @Test
    fun parsesKernelPlanDetailAndStepEvents() {
        val events = mutableListOf<HashcatEvent>()
        val parser = HashcatOutputParser(onEvent = events::add)

        parser.consume(
            """
            Hashcat kernel plan: 1|PROGRAM|main_kernel
            Hashcat kernel plan: 1|CACHE|main_kernel
            Hashcat kernel step: 1|PROGRAM|main_kernel|START
            Hashcat kernel detail: 1|PROGRAM|main_kernel|编译OpenCL源码
            Hashcat kernel step: 1|PROGRAM|main_kernel|DONE
            Hashcat kernel step: 1|CACHE|main_kernel|DONE|/data/user/0/android/cache/hashcat-cache-1000/kernels/abc.android-final-1f
            Hashcat kernel preparation complete
            """.trimIndent() + "\n"
        )
        parser.finish()

        val kernelEvents = events.filterNot { it is HashcatEvent.Output }
        assertEquals(7, kernelEvents.size)

        assertEquals(HashcatEvent.KernelPlan(1, "PROGRAM", "main_kernel"), kernelEvents[0])
        assertEquals(HashcatEvent.KernelPlan(1, "CACHE", "main_kernel"), kernelEvents[1])

        val start = kernelEvents[2] as HashcatEvent.KernelStep
        assertEquals(1, start.device)
        assertEquals("PROGRAM", start.kind)
        assertEquals("main_kernel", start.name)
        assertFalse(start.finished)
        assertNull(start.path)

        assertEquals(
            HashcatEvent.KernelDetail(1, "PROGRAM", "main_kernel", "编译OpenCL源码"),
            kernelEvents[3],
        )

        val done = kernelEvents[4] as HashcatEvent.KernelStep
        assertTrue(done.finished)
        assertNull(done.path)

        val cacheDone = kernelEvents[5] as HashcatEvent.KernelStep
        assertEquals("CACHE", cacheDone.kind)
        assertEquals("main_kernel", cacheDone.name)
        assertTrue(cacheDone.finished)
        assertEquals(
            "/data/user/0/android/cache/hashcat-cache-1000/kernels/abc.android-final-1f",
            cacheDone.path,
        )

        assertEquals(HashcatEvent.KernelReady, kernelEvents[6])
    }
}
