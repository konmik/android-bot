package com.zoffl.mybot.projects

fun interface CreateProject {
    suspend operator fun invoke(name: String, folder: String): String
}
