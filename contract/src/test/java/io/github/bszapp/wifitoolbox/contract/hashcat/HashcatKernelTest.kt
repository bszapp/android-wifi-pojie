package io.github.bszapp.wifitoolbox.contract.hashcat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HashcatKernelTest {
    @Test
    fun tracksPendingRunningAndFinishedProgressAccurately() {
        val empty = HashcatKernelSnapshot(state = HashcatKernelState.COMPILING)
        assertEquals(0, empty.completedSteps)
        assertEquals(0, empty.totalSteps)
        assertNull(empty.progressFraction)

        val steps = listOf(
            HashcatKernelStep("1:PROGRAM:shared_kernel", "设备1编译程序（shared_kernel）", startedAt = 100L, finishedAt = 500L),
            HashcatKernelStep("1:PROGRAM:main_kernel", "设备1编译程序（main_kernel）", startedAt = 500L, detail = "编译OpenCL源码"),
            HashcatKernelStep("1:CACHE:main_kernel", "设备1保存编译缓存（main_kernel）"),
            HashcatKernelStep("0:SELFTEST:GPU self-test", "计算设备自检（GPU self-test）"),
        )

        assertTrue(steps[0].isFinished)
        assertFalse(steps[0].isRunning)
        assertFalse(steps[0].isPending)

        assertTrue(steps[1].isRunning)
        assertFalse(steps[1].isFinished)
        assertFalse(steps[1].isPending)

        assertTrue(steps[2].isPending)
        assertFalse(steps[2].isRunning)
        assertFalse(steps[2].isFinished)

        val snapshot = HashcatKernelSnapshot(state = HashcatKernelState.COMPILING, steps = steps)
        assertEquals(1, snapshot.completedSteps)
        assertEquals(4, snapshot.totalSteps)
        assertEquals(0.25f, snapshot.progressFraction)
    }
}
