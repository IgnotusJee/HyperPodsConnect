package org.hyperpods.connect.pods

import org.hyperpods.connect.ipc.HeadphoneCommandTarget

/** Session-scoped gate for the dangerous arbitrary-byte send path. */
class RawHexSessionGate(private val debugBuild: Boolean) {
    private var active: Pair<String, HeadphoneCommandTarget>? = null

    @Synchronized
    fun unlock(sessionToken: String, target: HeadphoneCommandTarget): Boolean {
        if (!debugBuild || sessionToken.isBlank() || !target.isValid) return false
        active = sessionToken to target
        return true
    }

    @Synchronized
    fun lock(sessionToken: String? = null) {
        if (sessionToken == null || sessionToken == active?.first) {
            active = null
        }
    }

    @Synchronized
    fun canSend(sessionToken: String?, target: HeadphoneCommandTarget): Boolean =
        debugBuild && sessionToken != null && (sessionToken to target) == active

    @Synchronized
    fun retain(target: HeadphoneCommandTarget?) {
        if (active?.second != target) active = null
    }
}
