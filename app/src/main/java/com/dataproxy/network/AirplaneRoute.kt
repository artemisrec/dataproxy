package com.dataproxy.network

import kotlinx.coroutines.CancellationException

/**
 * Which way airplane mode is switched: as the assistant app when that works,
 * through Shizuku when it does not or a step of it fails.
 *
 * The two routes come in as functions so the choice is testable on the JVM.
 */
class AirplaneRoute(
    /** Why the assistant route cannot be used, or null when it can. */
    private val assistantProblem: () -> String?,
    private val assistant: suspend (on: Boolean) -> Unit,
    /** Why Shizuku cannot be used, or null when it can; follows "and" in a sentence. */
    private val shizukuProblem: () -> String?,
    private val shizuku: suspend (on: Boolean) -> Unit,
    private val log: (String) -> Unit = {},
) {
    /** Why airplane mode cannot be switched at all, or null when either route is there. */
    fun blocker(): String? {
        val noAssistant = assistantProblem() ?: return null
        val noShizuku = shizukuProblem() ?: return null
        return "$noAssistant and $noShizuku"
    }

    /** Throws with both reasons when neither route did it. */
    suspend fun set(on: Boolean) {
        val unavailable = assistantProblem()
        val first = if (unavailable != null) {
            unavailable
        } else {
            try {
                assistant(on)
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                "the assistant app could not switch it: ${AirplaneRestorer.describe(e)}".also(log)
            }
        }
        shizukuProblem()?.let { throw IllegalStateException("$first and $it") }
        try {
            shizuku(on)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw IllegalStateException("$first and Shizuku failed: ${AirplaneRestorer.describe(e)}", e)
        }
    }
}
