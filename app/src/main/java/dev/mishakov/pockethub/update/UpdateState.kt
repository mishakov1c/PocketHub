package dev.mishakov.pockethub.update

import java.io.File

internal sealed interface UpdateState {
    data object Idle : UpdateState
    data object Checking : UpdateState
    data class Current(val cached: Boolean) : UpdateState
    data class Available(val release: UpdateRelease, val cached: Boolean) : UpdateState
    data class Downloading(val release: UpdateRelease, val bytes: Long) : UpdateState
    data class Ready(val release: UpdateRelease, val file: File, val cached: Boolean) : UpdateState
    data class PreparingInstallation(val release: UpdateRelease) : UpdateState
    data class Failed(val operation: Operation, val release: UpdateRelease? = null, val cached: Boolean = false) : UpdateState

    enum class Operation { CHECK, DOWNLOAD, INSTALL }
}
