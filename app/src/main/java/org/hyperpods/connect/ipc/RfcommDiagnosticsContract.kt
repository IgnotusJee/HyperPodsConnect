package org.hyperpods.connect.ipc

object RfcommDiagnosticsContract {
    const val ACTION_LOCK_ON_UI_CLOSE = "org.hyperpods.connect.action.rfcomm_lock_on_ui_close"
    const val ACTION_RFCOMM_LOG_CONNECT = "org.hyperpods.connect.action.rfcomm_log_connect"
    const val ACTION_RFCOMM_LOG_DISCONNECT = "org.hyperpods.connect.action.rfcomm_log_disconnect"
    const val ACTION_RFCOMM_LOG_CLEAR = "org.hyperpods.connect.action.rfcomm_log_clear"
    const val ACTION_RFCOMM_LOG = "org.hyperpods.connect.action.rfcomm_log"
    const val ACTION_RFCOMM_DEBUG_UNLOCK = "org.hyperpods.connect.action.rfcomm_debug_unlock"
    const val ACTION_RFCOMM_DEBUG_LOCK = "org.hyperpods.connect.action.rfcomm_debug_lock"
    const val ACTION_RFCOMM_DEBUG_SEND = "org.hyperpods.connect.action.rfcomm_debug_send"
    const val EXTRA_RFCOMM_DEBUG_SESSION_TOKEN = "rfcomm_debug_session_token"
    val RFCOMM_DEBUG_CONTROL_ACTIONS = listOf(
        ACTION_RFCOMM_DEBUG_UNLOCK,
        ACTION_RFCOMM_DEBUG_LOCK,
        ACTION_RFCOMM_DEBUG_SEND,
    )
    val controlActions = RFCOMM_DEBUG_CONTROL_ACTIONS + listOf(
        ACTION_LOCK_ON_UI_CLOSE, ACTION_RFCOMM_LOG_CONNECT, ACTION_RFCOMM_LOG_DISCONNECT, ACTION_RFCOMM_LOG_CLEAR,
    )
}
