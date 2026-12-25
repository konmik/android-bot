package com.zoffl.android.bot.device

import java.lang.reflect.Method
import io.mockk.every
import io.mockk.mockkClass
import io.mockk.mockkStatic

fun mockNativeService(type: Class<*>, methods: Set<String>, answer: (Method, Array<out Any?>) -> Any?): Any {
    val service = mockkClass(type.kotlin)
    for (method in type.methods.filter { it.name in methods }) {
        every { method.invoke(service, *method.parameterTypes.map { any(it.kotlin) }.toTypedArray()) } answers {
            answer(method, invocation.args.toTypedArray())
        }
    }
    return service
}

fun mockNativeStatic(typeName: String, methodName: String, answer: () -> Any?) {
    val type = Class.forName(typeName)
    mockkStatic(type.kotlin)
    val method = type.getMethod(methodName)
    every { method.invoke(null) } answers { answer() }
}
