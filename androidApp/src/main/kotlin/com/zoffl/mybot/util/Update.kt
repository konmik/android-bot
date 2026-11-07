package com.zoffl.mybot.util

typealias Transform<T> = T.() -> T

typealias Update<T> = (Transform<T>) -> Unit
