package com.safetylog.app.util

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Runs post-save network work (webhook dispatch, cloud backup) on an application-owned
 * scope so it outlives screen navigation/ViewModel clearing. A real cancellation is
 * propagated (never reported as a dispatch failure); only a returned failure Result or a
 * non-cancellation exception invokes [onFailure].
 */
internal object PostSaveSync {

    fun launch(
        scope: CoroutineScope,
        onSuccess: () -> Unit = {},
        onFailure: (String?) -> Unit = {},
        block: suspend () -> Result<String>
    ): Job = scope.launch {
        try {
            val result = block()
            if (result.isSuccess) {
                onSuccess()
            } else {
                onFailure(result.exceptionOrNull()?.localizedMessage)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            onFailure(e.localizedMessage)
        }
    }
}
