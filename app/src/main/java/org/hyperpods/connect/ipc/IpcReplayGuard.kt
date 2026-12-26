package org.hyperpods.connect.ipc

internal class IpcReplayGuard(
    private val clock: () -> Long = System::currentTimeMillis,
    private val maxAgeMillis: Long = 30_000L,
    private val maxFutureSkewMillis: Long = 5_000L,
    private val capacity: Int = 256,
) {
    private val acceptedRequests = LinkedHashMap<String, Long>()

    @Synchronized
    fun accept(requestId: String, timestamp: Long): Boolean {
        val now = clock()
        if (timestamp < now - maxAgeMillis || timestamp > now + maxFutureSkewMillis) return false
        acceptedRequests.values.removeAll { it < now - maxAgeMillis }
        if (acceptedRequests.containsKey(requestId) || acceptedRequests.size >= capacity) return false
        acceptedRequests[requestId] = timestamp
        return true
    }
}
