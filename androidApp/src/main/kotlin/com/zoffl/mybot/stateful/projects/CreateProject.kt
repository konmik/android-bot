package com.zoffl.mybot.stateful.projects

import com.zoffl.mybot.result.Result

fun interface CreateProject {
    suspend operator fun invoke(name: String, folder: String): Result<String, String>
}
