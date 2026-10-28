package com.zoffl.mybot.backup

class BackupBusyException : IllegalStateException("Actions are running. Wait until they finish before backing up.")
