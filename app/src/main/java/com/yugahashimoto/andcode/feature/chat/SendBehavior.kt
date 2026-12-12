package com.yugahashimoto.andcode.feature.chat

import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.runtime.RuntimeCapabilities

enum class SendBehavior(val key: String, val label: Int) {
    STEER("steer", R.string.send_behavior_steer),
    QUEUE("queue", R.string.send_behavior_queue),
    INTERRUPT("interrupt", R.string.send_behavior_interrupt),
}

internal fun resolveSendBehavior(
    preference: String,
    capabilities: RuntimeCapabilities?,
    override: SendBehavior? = null,
): SendBehavior {
    if (capabilities?.forcesQueue == true) return SendBehavior.QUEUE
    val supported = capabilities?.supportsSteering == true
    val selected = override ?: SendBehavior.entries.firstOrNull { it.key == preference }
    return when {
        selected == SendBehavior.STEER && !supported -> SendBehavior.QUEUE
        selected != null -> selected
        supported -> SendBehavior.STEER
        else -> SendBehavior.INTERRUPT
    }
}
