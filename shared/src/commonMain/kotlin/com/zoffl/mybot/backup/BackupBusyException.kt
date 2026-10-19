package com.zoffl.mybot.backup

class BackupBusyException : IllegalStateException("Pi actions are running. Wait until they finish before backing up.")
