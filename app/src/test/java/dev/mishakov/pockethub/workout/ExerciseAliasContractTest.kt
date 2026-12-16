// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.pockethub.workout

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35])
class ExerciseAliasContractTest {
    private val scope = "00000000-0000-4000-8000-000000000001"
    private val other = "00000000-0000-4000-8000-000000000002"
    private fun id(n: Int) = "71000000-0000-4000-8000-000000000" + n.toString().padStart(3, '0')
    private val push = StandardExercise.PUSH_UP.id
    private val pull = StandardExercise.PULL_UP.id

    @Test fun exactDesktopEventsPreserveNamesUnknownIdentitiesConflictsAndCycles() {
        val fixture = checkNotNull(javaClass.getResourceAsStream("/tests/fixtures/workout-exercise-alias-v1.jsonl"))
            .bufferedReader(Charsets.UTF_8).use { it.readText() }
        assertEquals("edfb0bc325ad41bf4f8f73987c6082d2218f786879115b8558ab594e1c25f86f", digest(fixture))
        val records = fixture.trimEnd().lines().map { body ->
            exerciseAliasName(JSONObject(body).getString("eventId")) to body
        }
        assertEquals(9, records.size)
        for ((name, body) in records) assertEquals(body, ExerciseAliasEvent.decode(scope, name, body).encode())
        val known = (101..105).map(::id).toSet()
        fun resolve(size: Int, source: Int, catalog: Set<String> = known) =
            ExerciseAliasGraph(scope, records.take(size).asReversed()).resolve(id(source), catalog)
        assertEquals(EffectiveExercise(push, AliasResolution.LINKED), resolve(2, 101))
        assertEquals(EffectiveExercise(push, AliasResolution.LINKED), resolve(3, 102))
        assertEquals(EffectiveExercise(id(103), AliasResolution.SEPARATE), resolve(3, 103))
        assertEquals(EffectiveExercise(id(101), AliasResolution.CONFLICT), resolve(5, 101))
        assertEquals(EffectiveExercise(push, AliasResolution.LINKED), resolve(6, 101))
        assertEquals(EffectiveExercise(id(104), AliasResolution.UNKNOWN_TARGET), resolve(7, 104, known - id(105)))
        assertEquals(EffectiveExercise(id(105), AliasResolution.LINKED), resolve(7, 104))
        assertEquals(EffectiveExercise(id(104), AliasResolution.CYCLE), resolve(8, 104))
        assertEquals(EffectiveExercise(id(105), AliasResolution.CYCLE), resolve(8, 105))
        assertEquals(EffectiveExercise(id(105), AliasResolution.LINKED), resolve(9, 104))
        assertEquals(EffectiveExercise(id(105), AliasResolution.SEPARATE), resolve(9, 105))
    }

    @Test fun malformedDuplicateFutureAndForeignEnvelopesRejectBeforeProjection() {
        val raw = ExerciseAliasEvent(scope, id(10), id(101), emptyList(), push).encode()
        val name = exerciseAliasName(id(10))
        listOf(
            raw.replace("\"schemaVersion\":1", "\"schemaVersion\":1.0"),
            raw.replace("\"schemaVersion\":1", "\"schemaVersion\":2"),
            raw.replace("\"schemaVersion\":1", "\"schemaVersion\":\"1\""),
            "{\"targetExerciseId\":null," + raw.drop(1),
            raw.replace("}", ",\"future\":true}"),
            raw.replace(",\"parents\":[]", ""),
            raw.replace("\"$push\"", "null"),
            raw.replace("\"$push\"", "\"00000000-0000-0000-0000-000000000000\""),
            raw + "{}",
            " ".repeat(MAX_ALIAS_FILE) + raw
        ).forEach { assertTrue(runCatching { ExerciseAliasEvent.decode(scope, name, it) }.isFailure) }
        assertTrue(runCatching { ExerciseAliasEvent.decode(other, name, raw) }.isFailure)
        assertTrue(runCatching { ExerciseAliasEvent.decode(scope, exerciseAliasName(id(12)), raw) }.isFailure)
        assertTrue(runCatching { ExerciseAliasEvent(scope, id(10), push, emptyList(), pull) }.isFailure)
    }

    @Test fun causalGraphRejectsMismatchAndIncompleteOrStructuralCycles() {
        fun event(number: Int, source: Int, parents: List<Int>, target: String? = push): Pair<String, String> =
            exerciseAliasName(id(number)) to ExerciseAliasEvent(scope, id(number), id(source), parents.map(::id), target).encode()
        val base = event(11, 101, emptyList())
        assertEquals(push, ExerciseAliasGraph(scope, listOf(base, base)).resolve(id(101), emptySet()).id)
        listOf(
            listOf(base, event(11, 101, emptyList(), pull)),
            listOf(base, event(12, 102, listOf(11))),
            listOf(base, event(12, 101, listOf(10))),
            listOf(event(10, 101, listOf(11)), event(11, 101, listOf(10))),
            (1..65).map { event(it, 101, emptyList()) }
        ).forEach { assertTrue(runCatching { ExerciseAliasGraph(scope, it) }.isFailure) }
    }
}
