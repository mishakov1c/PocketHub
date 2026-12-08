package dev.mishakov.pockethub.data.timer

import dev.mishakov.pockethub.model.timers.PomodoroConfig
import dev.mishakov.pockethub.model.timers.TabataConfig
import dev.mishakov.pockethub.model.timers.TimerConfig
import dev.mishakov.pockethub.model.timers.TimerConfigCodec
import dev.mishakov.pockethub.model.timers.TimerKind
import dev.mishakov.pockethub.model.timers.TimerSession
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

class TimerRepository(private val dao: TimerDao) {
    val sessions: Flow<List<TimerSession>> =
        dao.observeSessions().map { rows -> rows.mapNotNull(TimerMapping::toModel) }

    val pomodoroSettings: Flow<PomodoroConfig> =
        dao.observePomodoroSettings().map { row ->
            row?.let {
                PomodoroConfig(
                    workMinutes = it.workMinutes,
                    shortBreakMinutes = it.shortMinutes,
                    longBreakMinutes = it.longMinutes,
                    intervalsBeforeLongBreak = it.intervalsBeforeLong
                )
            } ?: PomodoroConfig()
        }

    val tabataPresets: Flow<List<TabataPreset>> = dao.observeTabataPresets().map { rows ->
        rows.mapNotNull { row ->
            val config = TimerConfigCodec.decode(row.config) as? TimerConfig.Tabata ?: return@mapNotNull null
            TabataPreset(id = row.id, name = row.name, config = config.values)
        }
    }

    suspend fun sessionsNow(): List<TimerSession> =
        dao.getSessions().mapNotNull(TimerMapping::toModel)

    suspend fun sessionNow(kind: TimerKind): TimerSession? =
        dao.getSessionByKind(kind.id)?.let(TimerMapping::toModel)

    suspend fun saveSession(session: TimerSession) = dao.saveSession(TimerMapping.toEntity(session))

    suspend fun deleteSession(id: String) = dao.deleteSession(id)

    suspend fun deleteSessionsOf(kind: TimerKind) = dao.deleteSessionsByKind(kind.id)

    suspend fun clearSessions() = dao.clearSessions()

    suspend fun pomodoroSettingsNow(): PomodoroConfig {
        val row = dao.getPomodoroSettings() ?: return PomodoroConfig()
        return PomodoroConfig(
            workMinutes = row.workMinutes,
            shortBreakMinutes = row.shortMinutes,
            longBreakMinutes = row.longMinutes,
            intervalsBeforeLongBreak = row.intervalsBeforeLong
        )
    }

    suspend fun savePomodoroSettings(config: PomodoroConfig) {
        dao.savePomodoroSettings(
            PomodoroSettingsEntity(
                workMinutes = config.workMinutes,
                shortMinutes = config.shortBreakMinutes,
                longMinutes = config.longBreakMinutes,
                intervalsBeforeLong = config.intervalsBeforeLongBreak
            )
        )
    }

    suspend fun saveTabataPreset(name: String, config: TabataConfig): String {
        val id = "tabata-" + java.util.UUID.randomUUID().toString()
        saveTabataPreset(id, name, config, System.currentTimeMillis())
        return id
    }

    suspend fun saveTabataPreset(id: String, name: String, config: TabataConfig, createdAtMs: Long = System.currentTimeMillis()) {
        dao.saveTabataPreset(
            TabataPresetEntity(
                id = id,
                name = name,
                config = TimerConfigCodec.encode(TimerConfig.Tabata(config)),
                createdAtMs = createdAtMs
            )
        )
    }

    suspend fun deleteTabataPreset(id: String) = dao.deleteTabataPreset(id)
}

data class TabataPreset(
    val id: String,
    val name: String,
    val config: TabataConfig
)
