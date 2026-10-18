package com.zoffl.mybot

interface Platform {
    val name: String
}

expect fun getPlatform(): Platform