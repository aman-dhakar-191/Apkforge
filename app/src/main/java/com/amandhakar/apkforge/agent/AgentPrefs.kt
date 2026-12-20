package com.amandhakar.apkforge.agent

import android.content.Context

/** Settings > AI agents. Everything is off until the user turns it on. */
class AgentPrefs(context: Context) {
    private val p = context.getSharedPreferences("apkforge_agents", Context.MODE_PRIVATE)

    /** Agent apps (like Agent Bridge) may use Apkforge's tools at all. */
    var enabled: Boolean
        get() = p.getBoolean("enabled", false)
        set(v) = p.edit().putBoolean("enabled", v).apply()
}
