package org.hyperpods.connect.ipc

import android.content.Context
import java.util.UUID
import moe.chenxy.headphones.core.operation.FeatureCommand

/** Brand-neutral command entry point shared by App UI and HyperOS adapters. */
object HeadphoneCommandClient {
    fun execute(
        context: Context,
        target: HeadphoneCommandTarget,
        command: FeatureCommand,
        requestId: String = UUID.randomUUID().toString(),
    ): String {
        context.sendIdentitySharedBroadcast(
            HeadphoneIpcContract.commandIntent(
                command = IpcCommandPayload.from(command),
                requestId = requestId,
                target = target,
            ),
        )
        return requestId
    }
}
