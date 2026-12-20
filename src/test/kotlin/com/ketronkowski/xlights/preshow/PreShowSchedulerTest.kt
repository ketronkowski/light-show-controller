package com.ketronkowski.xlights.preshow

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

class PreShowSchedulerTest {

    private val pass = PreShowProperties.PassSchedule("jukebox", "0 38 16 * * *", layers = listOf("Jukebox"))

    private fun scheduler(service: PreShowService, waitSeconds: Long, sleeps: MutableList<Long>) =
        PreShowScheduler(mock(), service, mock(), PreShowProperties(busyWaitSeconds = waitSeconds)).also {
            it.sleep = { ms -> sleeps.add(ms) }
        }

    @Test
    fun `a pass that finds another run going waits for it, then runs`() {
        val service = mock<PreShowService>()
        whenever(service.run(any(), any(), any(), any()))
            .doThrow(PreShowBusyException())
            .doReturn(mock())
        // Busy for two polls, then the camera pass finishes.
        whenever(service.busy).doReturn(true, true, false)
        val sleeps = mutableListOf<Long>()

        scheduler(service, 120, sleeps).fire(pass)

        verify(service, times(2)).run(any(), any(), any(), any())
        assertEquals(2, sleeps.size)
    }

    @Test
    fun `with no wait configured a busy pass is skipped`() {
        val service = mock<PreShowService>()
        whenever(service.run(any(), any(), any(), any())).doThrow(PreShowBusyException())
        val sleeps = mutableListOf<Long>()

        scheduler(service, 0, sleeps).fire(pass)

        verify(service, times(1)).run(any(), any(), any(), any())
        assertEquals(0, sleeps.size)
    }

    @Test
    fun `a pass still busy after the wait runs once more and is skipped`() {
        val service = mock<PreShowService>()
        whenever(service.run(any(), any(), any(), any())).doThrow(PreShowBusyException())
        whenever(service.busy).doReturn(true)
        val sleeps = mutableListOf<Long>()

        // A 1 s wait with 0.6 s per poll expires after two polls.
        PreShowScheduler(mock(), service, mock(), PreShowProperties(busyWaitSeconds = 1)).also {
            it.sleep = { ms -> sleeps.add(ms); Thread.sleep(600) }
        }.fire(pass)

        verify(service, times(2)).run(any(), any(), any(), any())
    }
}
