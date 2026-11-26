package com.tgtv.videotv.store

import android.content.Context

/**
 * Hidden "Continue Watching" cards. Dismissing is a list-management action,
 * not a progress clear: the saved position stays intact and playback still
 * resumes from it when the title is opened from its normal library row.
 * Mirrors mobile's WatchProgress.dismiss().
 */
object ContinueDismissals {
    private const val PREFS = "tgtv_continue_dismissed"
    private const val KEY = "dismissed"
    private const val SEP = "\u0001"

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun keyOf(chatId: Long, messageId: Long, fileName: String): String =
        if (chatId != 0L || messageId != 0L) {
            "$chatId:$messageId"
        } else {
            "file:${fileName.lowercase()}"
        }

    fun dismissed(context: Context): Set<String> =
        prefs(context).getString(KEY, null)
            ?.split(SEP)
            ?.filterTo(LinkedHashSet()) { it.isNotBlank() }
            ?: emptySet()

    fun dismiss(context: Context, chatId: Long, messageId: Long, fileName: String) {
        val set = dismissed(context).toMutableSet()
        set.add(keyOf(chatId, messageId, fileName))
        prefs(context).edit().putString(KEY, set.joinToString(SEP)).apply()
    }

    fun isDismissed(context: Context, chatId: Long, messageId: Long, fileName: String): Boolean =
        keyOf(chatId, messageId, fileName) in dismissed(context)
}
