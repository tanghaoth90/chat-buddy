package dev.oral.peer

import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.withTimeoutOrNull

// Amortise the fixed per-native-call cost by briefly waiting for more sentence fragments.
// A normally closed channel means "no more fragments"; it must not be treated as a failed receive.
internal suspend fun ReceiveChannel<String>.completeInitialGroup(
    first: String,
    minChars: Int = 60,
    waitMs: Long = 350,
): String {
    val group = StringBuilder(first)
    withTimeoutOrNull(waitMs) {
        while (group.length < minChars) {
            val extra = receiveCatching().getOrNull() ?: break
            group.append(' ').append(extra)
        }
    }
    return group.toString()
}
