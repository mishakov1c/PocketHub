package dev.mishakov.pockethub.ui

/** An occurrence action requested by a notification tap. */
data class ReminderActionRequest(
    val kind: Kind,
    val seriesId: String,
    val slots: List<String>,
    val expectedEffective: String?,
    val expectedEpoch: String? = null
) {
    enum class Kind { OPEN, LEGACY_OPEN, SNOOZE, MOVE, SKIP }
}
