package com.zoffl.mybot.stateful.projects

import com.zoffl.mybot.util.Result

fun interface CreateProject {
    suspend operator fun invoke(name: String, folder: String): Result<String, String>
}
