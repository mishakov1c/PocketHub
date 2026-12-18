package dev.mishakov.pockethub.sync

import android.util.JsonReader
import android.util.JsonToken
import dev.mishakov.pockethub.data.OccurrenceTimingAudit
import dev.mishakov.pockethub.data.OccurrenceTimingEdit
import dev.mishakov.pockethub.data.ReminderOccurrenceEntity
import dev.mishakov.pockethub.model.OccurrenceState
import dev.mishakov.pockethub.model.ReminderDates
import java.io.StringReader
import java.security.MessageDigest
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/** Independent optional history document. Never applied as a reminder revision. */
internal object OccurrenceAuditWireV1 {
    const val DIRECTORY = "occurrence-audit-v1"
    private const val LIMIT = 32
    const val MAX_BYTES = 8192

    data class Binding(val spaceId: String, val revision: SyncRevision, val occurrence: ReminderOccurrenceEntity) {
        init { require(UUID.fromString(spaceId).toString() == spaceId) }

        val payloadSha256 get() = fingerprint(occurrence)
        val name get() = "audit-" + digest(
            "pockethub-appshelf/occurrence-audit-key-v1", spaceId, occurrence.id,
            revision.counter.toString(), revision.deviceId, payloadSha256
        ) + ".json"
    }

    fun fingerprint(row: ReminderOccurrenceEntity): String = digest(
        "pockethub-appshelf/occurrence-payload-v1", row.id, row.seriesId, row.originalSlot,
        row.state, row.effectiveLocal, row.baseCounter?.toString(), row.baseDevice, row.changedLocal
    )

    private fun digest(vararg atoms: String?): String {
        val sha = MessageDigest.getInstance("SHA-256")
        for (atom in atoms) {
            if (atom == null) sha.update("-1:".toByteArray(Charsets.US_ASCII))
            else {
                val raw = atom.toByteArray(Charsets.UTF_8)
                sha.update((raw.size.toString() + ":").toByteArray(Charsets.US_ASCII))
                sha.update(raw)
            }
        }
        return sha.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    fun encode(binding: Binding, audit: OccurrenceTimingAudit): String {
        validate(binding, audit)
        val current = binding.occurrence
        return JSONObject().put("schema", 1).put("spaceId", binding.spaceId)
            .put("seriesId", current.seriesId).put("occurrenceId", current.id)
            .put("originalSlot", current.originalSlot).put("head", JSONObject()
                .put("counter", binding.revision.counter.toString()).put("device", binding.revision.deviceId)
                .put("payloadSha256", binding.payloadSha256))
            .put("earlierUnknown", audit.earlierUnknown).put("entries", JSONArray().apply {
                audit.edits.forEach { edit ->
                    put(JSONObject().put("kind", edit.state.key).put("fromLocal", edit.from)
                        .put("toLocal", edit.to).put("changedLocal", edit.at))
                }
            }).toString().also { require(it.toByteArray(Charsets.UTF_8).size <= MAX_BYTES) }
    }

    fun decode(binding: Binding, name: String, document: String): OccurrenceTimingAudit {
        require(name == binding.name && document.toByteArray(Charsets.UTF_8).size <= MAX_BYTES)
        val current = binding.occurrence
        return JsonReader(StringReader(document)).use { r ->
            var gap: Boolean? = null
            var edits: List<OccurrenceTimingEdit>? = null
            r.objectFields(setOf("schema", "spaceId", "seriesId", "occurrenceId", "originalSlot", "head",
                "earlierUnknown", "entries")) { name ->
                when (name) {
                    "schema" -> require(r.peek() == JsonToken.NUMBER && r.nextString() == "1")
                    "spaceId" -> require(r.wireString() == binding.spaceId)
                    "seriesId" -> require(r.wireString() == current.seriesId)
                    "occurrenceId" -> require(r.wireString() == current.id)
                    "originalSlot" -> require(r.wireString() == current.originalSlot)
                    "head" -> r.objectFields(setOf("counter", "device", "payloadSha256")) { head ->
                        val expected = when (head) {
                            "counter" -> binding.revision.counter.toString()
                            "device" -> binding.revision.deviceId
                            else -> binding.payloadSha256
                        }
                        require(r.wireString() == expected)
                    }
                    "earlierUnknown" -> {
                        require(r.peek() == JsonToken.BOOLEAN)
                        gap = r.nextBoolean()
                    }
                    "entries" -> {
                        r.beginArray()
                        val list = mutableListOf<OccurrenceTimingEdit>()
                        while (r.hasNext()) {
                            require(list.size < LIMIT)
                            val values = mutableMapOf<String, String>()
                            r.objectFields(setOf("kind", "fromLocal", "toLocal", "changedLocal")) {
                                values[it] = r.wireString()
                            }
                            list += OccurrenceTimingEdit(
                                requireNotNull(OccurrenceState.fromKey(values.getValue("kind"))),
                                values.getValue("fromLocal"), values.getValue("toLocal"), values.getValue("changedLocal")
                            )
                        }
                        r.endArray()
                        edits = list
                    }
                }
            }
            require(r.peek() == JsonToken.END_DOCUMENT)
            OccurrenceTimingAudit(requireNotNull(edits), requireNotNull(gap)).also { validate(binding, it) }
        }
    }

    private fun JsonReader.objectFields(required: Set<String>, read: (String) -> Unit) {
        beginObject()
        val seen = mutableSetOf<String>()
        while (hasNext()) {
            val field = nextName()
            require(field in required && seen.add(field))
            read(field)
        }
        endObject()
        require(seen == required)
    }

    private fun JsonReader.wireString(): String {
        require(peek() == JsonToken.STRING)
        return nextString()
    }

    private fun validate(binding: Binding, audit: OccurrenceTimingAudit) {
        val row = binding.occurrence
        val edits = audit.edits
        require(edits.size in 1..LIMIT && edits.all {
            it.state.isDeliverable && listOf(it.from, it.to, it.at).all { time ->
                time.length == 19 && ReminderDates.parseStorage(time) != null
            }
        })
        // Only publish an active head with a provenance chain corroborated by its tuple.
        val tail = edits.last()
        require(row.stateValue()?.isDeliverable == true && tail.state.key == row.state &&
            tail.to == row.effectiveLocal && row.changedLocal == tail.at)
        require(audit.earlierUnknown || edits.first().from == row.originalSlot)
        require(edits.zipWithNext().all { (a, b) -> a.to == b.from })
    }
}
