package com.aetheros.app.brain

/**
 * Notification brain policy (beat-Skydive limitation #8), pure and
 * tested. Rules that never bend:
 *  - Read only when the user granted notification access.
 *  - Summarize on request; never auto-reply, never auto-dismiss,
 *    never act on a notification without an explicit user command.
 *  - Protected packages (banking/wallet) are counted, never quoted.
 *  - OTP/verification content is never read aloud or stored.
 * The listener service only feeds this policy; it decides nothing.
 */
data class NotificationItem(
    val packageName: String,
    val appLabel: String,
    val title: String,
    val text: String,
    val postedAtMs: Long,
)

object NotificationBrain {

    const val MAX_KEPT = 50

    private val secretPatterns = listOf(
        Regex("(?i)\\botp\\b"), Regex("(?i)verification code"),
        Regex("(?i)one[- ]time"), Regex("(?i)\\bpin\\b"),
        Regex("\\b\\d{4,8}\\b.*(?i)(code|otp)"),
        Regex("(?i)(code|otp).*\\b\\d{4,8}\\b"),
    )

    fun containsSecret(item: NotificationItem): Boolean {
        val haystack = "${item.title} ${item.text}"
        return secretPatterns.any { it.containsMatchIn(haystack) }
    }

    /**
     * What may be shown/spoken for one item. [isProtectedPackage]
     * comes from ProtectedZones in the caller (kept injectable so
     * this policy stays pure).
     */
    fun safeSummaryLine(
        item: NotificationItem,
        isProtectedPackage: (String) -> Boolean,
    ): String = when {
        isProtectedPackage(item.packageName) ->
            "${item.appLabel}: protected notification (content nahi parh sakta)"
        containsSecret(item) ->
            "${item.appLabel}: verification wali notification (code nahi bata sakta)"
        else -> {
            val title = item.title.trim()
            val text = item.text.trim().take(120)
            when {
                title.isNotEmpty() && text.isNotEmpty() ->
                    "${item.appLabel}: $title — $text"
                title.isNotEmpty() -> "${item.appLabel}: $title"
                text.isNotEmpty() -> "${item.appLabel}: $text"
                else -> "${item.appLabel}: notification"
            }
        }
    }

    /** Grouped counts + safe lines, newest first, capped. */
    fun summarize(
        items: List<NotificationItem>,
        isProtectedPackage: (String) -> Boolean,
        maxLines: Int = 10,
    ): List<String> {
        if (items.isEmpty()) return listOf("Koi nayi notification nahi.")
        val sorted = items.sortedByDescending { it.postedAtMs }
        val lines = ArrayList<String>()
        val byApp = sorted.groupingBy { it.appLabel }.eachCount()
        lines += byApp.entries
            .sortedByDescending { it.value }
            .joinToString(", ") { "${it.key} ${it.value}" }
        sorted.take(maxLines).forEach { item ->
            lines += safeSummaryLine(item, isProtectedPackage)
        }
        return lines
    }

    /** Bounded in-memory store: newest [MAX_KEPT], secrets unquoted. */
    class Store {
        private val items = ArrayList<NotificationItem>()

        @Synchronized
        fun add(item: NotificationItem) {
            items.removeAll {
                it.packageName == item.packageName &&
                    it.title == item.title && it.text == item.text
            }
            items += item
            while (items.size > MAX_KEPT) items.removeAt(0)
        }

        @Synchronized
        fun remove(packageName: String, title: String) {
            items.removeAll {
                it.packageName == packageName && it.title == title
            }
        }

        @Synchronized
        fun snapshot(): List<NotificationItem> = items.toList()

        @Synchronized
        fun clear() = items.clear()
    }

    /** The one shared store the listener feeds and the router reads. */
    val store = Store()
}
