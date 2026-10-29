package com.zoffl.mybot.projects

import com.zoffl.mybot.result.Result

fun interface CreateProject {
    suspend operator fun invoke(name: String, folder: String): Result<String, String>
}
