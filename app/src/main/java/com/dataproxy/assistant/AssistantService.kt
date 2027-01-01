package com.dataproxy.assistant

import android.service.voice.VoiceInteractionService

/**
 * What makes DataProxy an assistant app. Android binds it, also right after a
 * restart, while we hold the role. It listens for nothing; it is only here so
 * [AssistantAirplane] can ask for a session.
 */
class AssistantService : VoiceInteractionService() {

    override fun onReady() {
        super.onReady()
        connected = this
        AssistantAirplane.rememberRole(this)
    }

    override fun onShutdown() {
        connected = null
        super.onShutdown()
    }

    override fun onDestroy() {
        connected = null
        super.onDestroy()
    }

    companion object {
        /** The instance Android is connected to, null while it is not. */
        @Volatile
        var connected: AssistantService? = null
            private set
    }
}
