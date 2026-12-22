// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.pockethub.workout

import dev.mishakov.pockethub.sync.transport.WorkoutDirectory
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal data class AliasCacheEntry(val name: String, val body: String, val confirmed: Boolean)

internal class ExerciseAliasTransfer(
    private val space: String,
    private val directory: WorkoutDirectory,
    private val guard: suspend () -> Unit
) {
    private data class Checked(val raw: AliasCacheEntry, val event: ExerciseAliasEvent)

    private fun check(files: List<AliasCacheEntry>): Map<String, Checked> {
        require(files.size <= MAX_ALIAS_FILES)
        val byEvent = linkedMapOf<String, Checked>()
        var size = 0L
        for (file in files) {
            size += file.body.encodeToByteArray(throwOnInvalidSequence = true).size
            require(size <= MAX_ALIAS_BYTES)
            val decoded = ExerciseAliasEvent.decode(space, file.name, file.body)
            require(byEvent.put(decoded.id, Checked(file, decoded)) == null)
        }
        validate(byEvent)
        return byEvent
    }

    private fun validate(files: Map<String, Checked>) {
        ExerciseAliasGraph(space, files.values.map { it.raw.name to it.raw.body })
    }

    private suspend fun checkGuard() {
        currentCoroutineContext().ensureActive()
        guard()
        currentCoroutineContext().ensureActive()
    }

    private suspend fun readRemote(required: Map<String, Checked>, allowAbsent: Boolean): Map<String, Checked> {
        checkGuard()
        val initial = directory.listIfPresent()
        if (initial == null) {
            require(allowAbsent && required.values.none { it.raw.confirmed })
            checkGuard()
            return emptyMap()
        }
        require(initial.size <= MAX_ALIAS_FILES && initial.toSet().size == initial.size)
        require(initial.all(::isExerciseAliasFile))
        var bytes = 0L
        val downloaded = initial.sorted().map { name ->
            checkGuard()
            val body = directory.read(name)
            val length = body.encodeToByteArray(throwOnInvalidSequence = true).size
            bytes += length
            require(length in 1..MAX_ALIAS_FILE && bytes <= MAX_ALIAS_BYTES)
            AliasCacheEntry(name, body, confirmed = true)
        }
        val remote = check(downloaded)
        for ((id, prior) in required) {
            val actual = remote[id]
            require(if (actual == null) !prior.raw.confirmed else actual.raw.body == prior.raw.body)
        }
        checkGuard()
        val again = directory.listNames()
        require(again.size == initial.size && again.toSet() == initial.toSet())
        checkGuard()
        return remote
    }

    // A pull-only exchange with an absent sibling never creates it. Only already-confirmed local
    // user choices in this exact scope can enter the outbox. No intent or label can wake transport.
    suspend fun exchange(saved: List<AliasCacheEntry>): List<AliasCacheEntry> {
        val local = check(saved)
        val remote = readRemote(local, allowAbsent = true).toMutableMap()
        val merged = local + remote
        validate(merged)
        val pending = (merged.keys - remote.keys).toMutableSet()
        if (pending.isEmpty()) return remote.toSortedMap().values.map { it.raw }
        checkGuard()
        if (directory.listIfPresent() == null) {
            checkGuard()
            directory.createFolder()
        }
        while (pending.isNotEmpty()) {
            val id = pending.sorted().firstOrNull { key -> merged.getValue(key).event.parents.all(remote::containsKey) }
                ?: error("Missing alias parent")
            val item = merged.getValue(id)
            checkGuard()
            directory.createIfAbsent(item.raw.name, item.raw.body)
            checkGuard()
            require(directory.read(item.raw.name) == item.raw.body)
            remote[id] = item.copy(raw = item.raw.copy(confirmed = true))
            pending -= id
        }
        return readRemote(remote, allowAbsent = false).toSortedMap().values.map { it.raw }
    }
}
