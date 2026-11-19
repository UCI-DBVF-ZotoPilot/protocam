package com.sam6fa50.protocam.take

/**
 * Operator labels written into each take's sidecar, so what was in front of
 * the camera is recorded by the machine rather than reconstructed later (two
 * of nine field takes on 2026-11-18 carried wrong hand-written labels). Keys
 * and values are free text; the well-known keys get their own fields in the
 * settings sheet. Text form for the `take_labels` extra and preferences:
 * `key=value;key=value`, with `;` and `=` not allowed in values.
 */
internal data class TakeLabels(val values: Map<String, String> = emptyMap()) {
    val isEmpty: Boolean get() = values.isEmpty()

    operator fun get(key: String): String? = values[key]

    fun with(key: String, value: String?): TakeLabels {
        val cleanKey = clean(key)
        val cleanValue = value?.let(::clean).orEmpty()
        if (cleanKey.isEmpty()) return this
        val updated = LinkedHashMap(values)
        if (cleanValue.isEmpty()) updated.remove(cleanKey) else updated[cleanKey] = cleanValue
        return TakeLabels(updated)
    }

    /** These labels, with [other]'s values replacing any of the same key. */
    fun plus(other: TakeLabels): TakeLabels = TakeLabels(LinkedHashMap(values).apply { putAll(other.values) })

    fun format(): String = values.entries.joinToString(";") { (key, value) -> "$key=$value" }

    companion object {
        const val EXTRA = "take_labels"

        const val BEACON = "beacon"
        const val MODE = "mode"
        const val DISTANCE_M = "distance_m"
        const val HEIGHT_M = "height_m"
        const val NOTES = "notes"

        /** The keys the settings sheet edits, in display order. */
        val EDITABLE = listOf(BEACON, MODE, DISTANCE_M, HEIGHT_M, NOTES)

        private const val MAX_LENGTH = 200

        private fun clean(text: String): String =
            text.replace(';', ',').replace('=', ':').replace('\n', ' ').trim().take(MAX_LENGTH)

        fun parse(text: String?): TakeLabels {
            if (text.isNullOrBlank()) return TakeLabels()
            var labels = TakeLabels()
            text.split(';').forEach { part ->
                val separator = part.indexOf('=')
                if (separator > 0) {
                    labels = labels.with(part.substring(0, separator), part.substring(separator + 1))
                }
            }
            return labels
        }
    }
}
