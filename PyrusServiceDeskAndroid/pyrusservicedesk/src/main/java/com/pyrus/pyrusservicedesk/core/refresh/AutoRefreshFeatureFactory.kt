package com.pyrus.pyrusservicedesk.core.refresh

import com.pyrus.pyrusservicedesk.PyrusServiceDesk
import com.pyrus.pyrusservicedesk._ref.whitetea.core.Actor
import com.pyrus.pyrusservicedesk._ref.whitetea.core.StoreFactory
import com.pyrus.pyrusservicedesk._ref.whitetea.core.logic.Logic
import com.pyrus.pyrusservicedesk.sdk.repositories.SdRepository
import com.pyrus.pyrusservicedesk.sdk.updates.LiveUpdates
import com.pyrus.pyrusservicedesk.sdk.updates.PreferencesManager
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive

private const val TAG = "AutoRefreshFeature"
private const val NO_UPDATES = -1L

internal class AutoRefreshFeatureFactory(
    private val storeFactory: StoreFactory,
    private val repository: SdRepository,
    private val preferencesManager: PreferencesManager,
) {

    fun create(
        liveUpdates: LiveUpdates
    ): AutoRefreshFeature = storeFactory.create(
        name = TAG,
        initialState = Unit,
        reducer = FeatureReducer(),
        actor = AutoRefreshActor(
            repository = repository,
            preferencesManager = preferencesManager,
            liveUpdates = liveUpdates,
        ),
        initialEffects = listOf(
            AutoRefreshContract.Effect.StartUpdates,
        ),
    )

}

private class FeatureReducer : Logic<Unit, Unit, AutoRefreshContract.Effect>() {
    override fun Result.update(message: Unit) {}
}

private class AutoRefreshActor(
    private val repository: SdRepository,
    private val preferencesManager: PreferencesManager,
    private val liveUpdates: LiveUpdates,
) : Actor<AutoRefreshContract.Effect, Unit> {

    @OptIn(ExperimentalCoroutinesApi::class)
    override fun handleEffect(effect: AutoRefreshContract.Effect): Flow<Unit> = when (effect) {
        is AutoRefreshContract.Effect.StartUpdates -> combine(
            liveUpdates.isStartedFlow(),
            preferencesManager.getLastActiveTimeFlow(),
            PyrusServiceDesk.sdIsOpenFlow(),
        ) { isStarted, lastActiveTime, sdIsOpen ->
            val interval = liveUpdates.getTicketsUpdateInterval(lastActiveTime)
            if (isStarted || sdIsOpen)
                AutoRefreshData(interval, lastActiveTime, sdIsOpen)
            else
                AutoRefreshData(NO_UPDATES, NO_UPDATES, sdIsOpen = false)
        }
            .distinctUntilChanged { oldData, newData ->
                !isRefreshRequired(oldData, newData)
            }
            .flatMapLatest { data ->
                startRefreshingIfNeed(data)
            }
    }

    private fun startRefreshingIfNeed(data: AutoRefreshData): Flow<Unit> {
        return if (data.interval == NO_UPDATES) {
            flow { }
        }
        else {
            flow {
                while (currentCoroutineContext().isActive) {
                    val interval = liveUpdates.getTicketsUpdateInterval(data.lastActiveTime)
                    if (interval == NO_UPDATES)
                        break
                    repository.sync()
                    delay(interval)
                }
            }
        }
    }

    private fun isRefreshRequired(oldData: AutoRefreshData, newData: AutoRefreshData): Boolean {
        return when {
            oldData.interval != newData.interval -> true
            oldData.lastActiveTime != newData.lastActiveTime -> true
            !oldData.sdIsOpen && newData.sdIsOpen -> true
            else -> false
        }
    }
}
