package com.zoffl.mybot.device

internal class HiddenCommandFailure : Exception {
    val code: String

    constructor(code: String, error: Throwable) : super(error.toString(), error) {
        this.code = code
    }

    constructor(code: String, message: String) : super(message) {
        this.code = code
    }
}
