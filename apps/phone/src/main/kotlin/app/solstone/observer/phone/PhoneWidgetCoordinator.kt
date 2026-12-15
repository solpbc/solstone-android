// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.content.Context
import android.util.Log
import androidx.glance.appwidget.updateAll
import app.solstone.observer.formfactor.phone.PhoneObserverWidgetModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class PhoneWidgetCoordinator internal constructor(
    private val updater: suspend () -> Unit,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val onUpdateFailure: (Throwable) -> Unit = { error ->
        Log.w(TAG, "widget update failed: ${error.javaClass.simpleName}", error)
    },
) {
    constructor(context: Context) : this(
        updater = {
            val appContext = context.applicationContext
            PhoneObserverWidget().updateAll(appContext)
        },
    )

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val refreshMutex = Mutex()
    private var hasUpdated = false
    private var lastUpdatedModel: PhoneObserverWidgetModel? = null

    fun updateAll() {
        scope.launch {
            refreshMutex.withLock {
                hasUpdated = false
                lastUpdatedModel = null
                runUpdateCatching()
            }
        }
    }

    /**
     * Runs [refreshModel] under [refreshMutex] and pushes a Glance update only when the resulting
     * model differs from the last successfully pushed model (or on the first update after startup
     * / [resetDedupe]). Records [lastUpdatedModel] only after [updater] completes without throwing
     * so a transient failure retries on the next tick.
     */
    fun refreshAndUpdateIfChanged(refreshModel: () -> PhoneObserverWidgetModel) {
        scope.launch {
            refreshMutex.withLock {
                val model = refreshModel()
                if (hasUpdated && lastUpdatedModel == model) return@withLock
                if (runUpdateCatching()) {
                    hasUpdated = true
                    lastUpdatedModel = model
                } else {
                    hasUpdated = false
                    lastUpdatedModel = null
                }
            }
        }
    }

    fun refreshAndUpdateAll(refreshModel: () -> PhoneObserverWidgetModel) {
        scope.launch {
            refreshMutex.withLock {
                val model = refreshModel()
                if (runUpdateCatching()) {
                    hasUpdated = true
                    lastUpdatedModel = model
                } else {
                    hasUpdated = false
                    lastUpdatedModel = null
                }
            }
        }
    }

    fun resetDedupe() {
        scope.launch {
            refreshMutex.withLock {
                hasUpdated = false
                lastUpdatedModel = null
            }
        }
    }

    private suspend fun runUpdateCatching(): Boolean = try {
        updater()
        onUpdateCompleteForTest?.invoke()
        true
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        onUpdateFailure(t)
        false
    }

    companion object {
        private const val TAG = "PhoneWidgetCoordinator"
        @Volatile internal var onUpdateCompleteForTest: (() -> Unit)? = null
    }
}
