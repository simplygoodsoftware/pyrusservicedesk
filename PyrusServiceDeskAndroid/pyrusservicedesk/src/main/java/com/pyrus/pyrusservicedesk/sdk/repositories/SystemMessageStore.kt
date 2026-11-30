package com.pyrus.pyrusservicedesk.sdk.repositories

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

internal class SystemMessageStore(
    private val idStore: IdStore
) {

    private val operatorResponseTimeMessageState: MutableStateFlow<String?> = MutableStateFlow(null)
    fun operatorResponseTimeMessageStateFlow(): StateFlow<String?> = operatorResponseTimeMessageState
}
