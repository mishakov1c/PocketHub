package dev.mishakov.pockethub.data.timer

import androidx.room.Entity
import androidx.room.PrimaryKey
import dev.mishakov.pockethub.model.timers.TimerConfig
import dev.mishakov.pockethub.model.timers.TimerConfigCodec
import dev.mishakov.pockethub.model.timers.TimerKind
import dev.mishakov.pockethub.model.timers.TimerPhase
import dev.mishakov.pockethub.model.timers.TimerSession
import dev.mishakov.pockethub.model.timers.TimerStatus

/** Persisted active timer session. Configuration is frozen inside [config]. */
@Entity(tableName = "timer_sessions")
data class TimerSessionEntity(
    @PrimaryKey val id: String,
    val kind: String,
    val status: String,
    val phase: String,
    val phaseStartedElapsedMs: Long,
    val phaseDurationMs: Long,
    val remainingAtPauseMs: Long,
    val round: Int,
    val cycle: Int,
    val completedWorkPhases: Int,
    val config: String,
    val startedWallMs: Long,
    val startedElapsedMs: Long
)

@Entity(tableName = "pomodoro_settings")
data class PomodoroSettingsEntity(
    @PrimaryKey val id: Int = 1,
    val workMinutes: Int = 25,
    val shortMinutes: Int = 5,
    val longMinutes: Int = 15,
    val intervalsBeforeLong: Int = 4
)

/** User tabata preset. The built-in standard preset is a code constant, not a row. */
@Entity(tableName = "tabata_presets")
data class TabataPresetEntity(
    @PrimaryKey val id: String,
    val name: String,
    val config: String,
    val createdAtMs: Long
)

object TimerMapping {
    fun toEntity(session: TimerSession): TimerSessionEntity = TimerSessionEntity(
        id = session.id,
        kind = session.kind.id,
        status = session.status.name,
        phase = session.phase.name,
        phaseStartedElapsedMs = session.phaseStartedElapsedMs,
        phaseDurationMs = session.phaseDurationMs,
        remainingAtPauseMs = session.remainingAtPauseMs,
        round = session.round,
        cycle = session.cycle,
        completedWorkPhases = session.completedWorkPhases,
        config = TimerConfigCodec.encode(session.config),
        startedWallMs = session.startedWallMs,
        startedElapsedMs = session.startedElapsedMs
    )

    /** Returns null for rows written by a future/unknown version instead of crashing. */
    fun toModel(entity: TimerSessionEntity): TimerSession? {
        val kind = TimerKind.entries.firstOrNull { it.id == entity.kind } ?: return null
        val status = runCatching { TimerStatus.valueOf(entity.status) }.getOrNull() ?: return null
        val phase = runCatching { TimerPhase.valueOf(entity.phase) }.getOrNull() ?: return null
        val config: TimerConfig = TimerConfigCodec.decode(entity.config) ?: return null
        if (config.kind != kind) return null
        return TimerSession(
            id = entity.id,
            kind = kind,
            status = status,
            phase = phase,
            phaseStartedElapsedMs = entity.phaseStartedElapsedMs,
            phaseDurationMs = entity.phaseDurationMs,
            remainingAtPauseMs = entity.remainingAtPauseMs,
            round = entity.round,
            cycle = entity.cycle,
            completedWorkPhases = entity.completedWorkPhases,
            config = config,
            startedWallMs = entity.startedWallMs,
            startedElapsedMs = entity.startedElapsedMs
        )
    }
}
