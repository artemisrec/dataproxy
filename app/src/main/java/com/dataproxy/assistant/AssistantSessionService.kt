package com.dataproxy.assistant

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService

class AssistantSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession = AssistantSession(this)
}

/**
 * A session with no window. Shown by our own request it sends that request,
 * shown by anything else (the assist gesture) it closes at once.
 */
private class AssistantSession(context: Context) : VoiceInteractionSession(context), SwitchSession {

    private val handler = Handler(Looper.getMainLooper())

    override fun onPrepareShow(args: Bundle?, showFlags: Int) {
        super.onPrepareShow(args, showFlags)
        setUiEnabled(false)
    }

    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        val id = args?.takeIf { it.containsKey(AssistantAirplane.REQUEST_ID) }
            ?.getInt(AssistantAirplane.REQUEST_ID)
        // After onShow has returned and the session counts as shown.
        handler.post { AssistantAirplane.switch(context).shown(id, this) }
    }

    override fun ask(on: Boolean) {
        startVoiceActivity(
            Intent(Settings.ACTION_VOICE_CONTROL_AIRPLANE_MODE)
                .addCategory(Intent.CATEGORY_DEFAULT)
                .putExtra(Settings.EXTRA_AIRPLANE_MODE_ENABLED, on),
        )
    }

    override fun close() = finish()

    // The default hides the session, and it is kept for the "off" that follows.
    override fun onTaskFinished(intent: Intent, taskId: Int) = Unit

    override fun onDestroy() {
        AssistantAirplane.switch(context).gone(this)
        super.onDestroy()
    }
}
