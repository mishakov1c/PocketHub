package dev.mishakov.pockethub.wallet

import dev.mishakov.pockethub.sync.transport.SyncHttpStatusException
import java.io.IOException
import kotlinx.coroutines.CancellationException

internal enum class WalletEnableStep { RECHECK, FOLDERS, CONDITIONAL_WRITE, KEYS, CONSENT, FIRST_EXCHANGE }
internal enum class WalletEnableProblem { CHANGED, CREATE_ONLY_UNVERIFIED, ACCESS, MISSING, LIMIT, NETWORK, UNVERIFIED }

// Carry only an enum, never the original provider message, path, body or identifiers.
internal class WalletEnableFailed(val step: WalletEnableStep, val problem: WalletEnableProblem) :
    IllegalArgumentException()

internal class WalletConditionalWriteUnverified : IllegalArgumentException()
internal class WalletPreviewChanged : IllegalArgumentException()

internal suspend fun <T> walletEnableStep(step: WalletEnableStep, action: suspend () -> T): T {
    try {
        return action()
    } catch (e: CancellationException) {
        throw e
    } catch (e: WalletAccountChanged) {
        throw e
    } catch (e: WalletNotConnected) {
        throw e
    } catch (e: WalletEnableFailed) {
        throw e
    } catch (e: Exception) {
        val problem = when (e) {
            is WalletPreviewChanged -> WalletEnableProblem.CHANGED
            is WalletConditionalWriteUnverified -> WalletEnableProblem.CREATE_ONLY_UNVERIFIED
            is SyncHttpStatusException -> when (e.status) {
                401, 403 -> WalletEnableProblem.ACCESS
                404 -> WalletEnableProblem.MISSING
                413, 429, 507 -> WalletEnableProblem.LIMIT
                405, 409, 412, 428, 501 -> if (step == WalletEnableStep.CONDITIONAL_WRITE) {
                    WalletEnableProblem.CREATE_ONLY_UNVERIFIED
                } else WalletEnableProblem.UNVERIFIED
                else -> WalletEnableProblem.UNVERIFIED
            }
            is IOException -> WalletEnableProblem.NETWORK
            else -> WalletEnableProblem.UNVERIFIED
        }
        throw WalletEnableFailed(step, problem)
    }
}
