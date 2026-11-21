package com.zoffl.mybot.fixtures

import com.zoffl.mybot.gateway.settings.ProviderEvent
import com.zoffl.mybot.gateway.settings.decodeProviderEvent
import com.zoffl.mybot.util.Result
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.transform
import kotlinx.serialization.json.JsonObject

fun Flow<JsonObject>.decodeProviderFrames(): Flow<Result<ProviderEvent, String>> = transform { frame ->
    when (val result = decodeProviderEvent(frame)) {
        is Result.Failure -> emit(result)
        is Result.Success -> result.value?.let { emit(Result.Success(it)) }
    }
}
