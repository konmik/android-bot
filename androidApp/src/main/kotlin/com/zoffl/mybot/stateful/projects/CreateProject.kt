package com.zoffl.mybot.stateful.projects

import com.zoffl.mybot.util.map

class CreateProject(private val manager: ProjectManager) {
    suspend operator fun invoke(name: String, folder: String) =
        manager.createUnselected(name, folder).map { it.folder }
}
