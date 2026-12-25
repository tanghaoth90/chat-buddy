package dev.oral.peer

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class SentenceGroupingTest {
    @Test
    fun shortClosedChannelIsDrainedAsOneGroupWithoutThrowing() = runBlocking {
        val channel = Channel<String>(2)
        channel.send("Ha, good to hear.")
        channel.send("A little sleep goes a long way.")
        channel.close()

        val first = channel.receive()
        val group = channel.completeInitialGroup(first, waitMs = 10)

        assertEquals("Ha, good to hear. A little sleep goes a long way.", group)
    }

    @Test
    fun timeoutReturnsBufferedFragmentsAndLeavesChannelOpen() = runBlocking {
        val channel = Channel<String>(Channel.UNLIMITED)
        channel.send("One.")
        channel.send("Two.")

        val group = channel.completeInitialGroup("Start.", minChars = 100, waitMs = 10)
        channel.send("Three.")

        assertEquals("Start. One. Two.", group)
        assertEquals("Three.", channel.receive())
    }
}
