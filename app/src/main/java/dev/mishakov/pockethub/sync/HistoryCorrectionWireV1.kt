package dev.mishakov.pockethub.sync

import dev.mishakov.pockethub.model.OccurrenceState
import java.security.MessageDigest
import java.util.UUID

/** Pure optional history wire format. Never installs an occurrence or changes delivery. */
internal object HistoryCorrectionWireV1 {
    const val DIRECTORY = "history-correction-v1"
    const val MAX_BYTES = 8192
    private const val KEY_DOMAIN = "pockethub-appshelf/history-correction-key-v1"
    private const val HEX = "0123456789abcdef"
    private val occurrenceId = Regex("occ-[0-9a-f]{64}")

    class ExpectedObject internal constructor(val name: String, private val body: String) {
        fun bytes(): ByteArray = body.toByteArray(Charsets.US_ASCII)

        /**
         * The body has exactly one representation. Reject extra/duplicate keys,
         * wrong order, malformed encodings and any substitution by comparing bytes.
         * The transport must enforce the byte limit while reading, before this check.
         */
        fun matches(name: String, bytes: ByteArray): Boolean =
            name == this.name && bytes.size <= MAX_BYTES && this.bytes().contentEquals(bytes)
    }

    /**
     * The caller must supply the current accepted head in the authenticated bound
     * space, with no pending authoritative write or conflict for this occurrence.
     * This codec can verify terminal v1 eligibility, not whether the caller still
     * holds that head or binding. Recheck them in the apply transaction.
     */
    fun forAcceptedHead(spaceId: String, collection: String, head: SyncChange): ExpectedObject {
        require(UUID.fromString(spaceId).toString() == spaceId)
        require(collection == ReminderSyncCollections.OCCURRENCES)
        require(head.schemaVersion == 1 && occurrenceId.matches(head.recordId))
        val payload = requireNotNull(head.payload)
        requireWellFormedUnicode(payload)
        val row = ReminderOccurrenceCodec.decode(head.recordId, payload)
        require(row.stateValue() == OccurrenceState.SKIPPED || row.stateValue() == OccurrenceState.COMPLETED)
        // The shared v1 fingerprint helper assumes its inputs can be encoded as
        // UTF-8 without replacement. JSON escapes may produce isolated surrogates.
        requireWellFormedUnicode(row.seriesId)
        row.baseDevice?.let(::requireWellFormedUnicode)
        val device = head.revision.deviceId
        requireWellFormedUnicode(device)
        val counter = head.revision.counter.toString()
        val payloadHash = OccurrenceAuditWireV1.fingerprint(row)
        val deviceJson = canonicalString(device)
        val body = "{\"schema\":1,\"spaceId\":\"" + spaceId +
            "\",\"occurrenceId\":\"" + row.id +
            "\",\"op\":\"cancel_result\",\"head\":{\"counter\":\"" + counter +
            "\",\"device\":" + deviceJson + ",\"payloadSha256\":\"" + payloadHash + "\"}}"
        require(body.length <= MAX_BYTES) { "History correction exceeds the byte limit" }
        val name = "correction-" + digest(KEY_DOMAIN, spaceId, row.id, counter, device, payloadHash) + ".json"
        return ExpectedObject(name, body)
    }

    private fun requireWellFormedUnicode(value: String) {
        var index = 0
        while (index < value.length) {
            val unit = value[index++]
            if (unit in '\uD800'..'\uDBFF') {
                require(index < value.length && value[index++] in '\uDC00'..'\uDFFF') {
                    "Invalid Unicode in accepted reminder head"
                }
            } else {
                require(unit !in '\uDC00'..'\uDFFF') { "Invalid Unicode in accepted reminder head" }
            }
        }
    }

    private fun canonicalString(value: String): String {
        require(value.length <= MAX_BYTES) { "History correction exceeds the byte limit" }
        return buildString {
            append('"')
            for (unit in value) {
                when (unit) {
                    '"', '\\' -> append('\\').append(unit)
                    in ' '..'~' -> append(unit)
                    else -> {
                        append("\\u")
                        val number = unit.code
                        append(HEX[number ushr 12])
                        append(HEX[(number ushr 8) and 15])
                        append(HEX[(number ushr 4) and 15])
                        append(HEX[number and 15])
                    }
                }
                require(length <= MAX_BYTES) { "History correction exceeds the byte limit" }
            }
            append('"')
        }
    }

    private fun digest(vararg atoms: String): String {
        val sha = MessageDigest.getInstance("SHA-256")
        for (atom in atoms) {
            val bytes = atom.toByteArray(Charsets.UTF_8)
            sha.update((bytes.size.toString() + ":").toByteArray(Charsets.US_ASCII))
            sha.update(bytes)
        }
        return buildString(64) {
            for (byte in sha.digest()) {
                val value = byte.toInt() and 255
                append(HEX[value ushr 4])
                append(HEX[value and 15])
            }
        }
    }
}
