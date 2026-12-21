package coverage

enum class Mode { First, Second, Third }

sealed interface Choice {
    data object A : Choice
    data object B : Choice
}

fun exhaustiveEnumWhen(mode: Mode): Int = when (mode) {
    Mode.First -> 1
    Mode.Second -> 2
    Mode.Third -> 3
}

fun exhaustiveSealedWhen(choice: Choice): Int = when (choice) {
    is Choice.A -> 1
    is Choice.B -> 2
}

suspend fun step(value: Int): Int = value + 1

fun singleSuspendBlock(flag: Boolean): suspend () -> Int = {
    val first = step(1)
    if (flag) first else 0
}

fun multiSuspendBlock(flag: Boolean): suspend () -> Int = {
    val first = step(1)
    val second = step(first)
    if (flag) second else 0
}

fun immediateSuspendBlock(flag: Boolean): suspend () -> Int = {
    if (flag) 1 else 2
}

data class PureDataHolder(val name: String, val count: Int = 0)

class ValidatedDataHolder(val name: String) {
    init {
        if (name.isEmpty()) throw IllegalArgumentException("empty")
    }
}
