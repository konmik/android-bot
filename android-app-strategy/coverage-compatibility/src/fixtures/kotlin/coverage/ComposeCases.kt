package coverage

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember

class Draft(val items: List<String>)

@Composable
fun memoized(draft: Draft, completed: () -> Unit) {
    consume { draft.items.firstOrNull(); completed() }
}

@Composable
fun memoizedDefault(draft: Draft = Draft(emptyList()), completed: () -> Unit) {
    consume { draft.items.firstOrNull(); completed() }
}

@Composable
fun defaultConditionalKey(flag: Boolean, draft: Draft = Draft(emptyList())) {
    val callback = remember(if (flag) draft else Draft(emptyList())) { { draft.items.size } }
    consume { callback() }
}

@Composable
fun defaultConditionalFactory(flag: Boolean, draft: Draft = Draft(emptyList())) {
    val value = remember(draft) { if (flag) "first" else "second" }
    consume { value.length }
}

@Composable
fun conditionalKey(flag: Boolean, completed: () -> Unit) {
    val callback = remember(if (flag) "first" else "second") { { completed() } }
    consume(callback)
}

@Composable
fun conditionalFactory(flag: Boolean) {
    val value = remember { if (flag) "first" else "second" }
    consume { value.length }
}

@Composable
fun nullableValue(value: String?) {
    if (value != null) consume { value.length }
}

fun ordinary(flag: Boolean): String = if (flag) "first" else "second"

@Composable
private fun consume(callback: () -> Unit) { callback() }

class Payload(val flag: Boolean)

fun payload() = Payload(true)

@Composable
fun dynamicDefault(value: Payload = payload()) { consume(value.flag) }

@Composable
fun conditionalDefault(flag: Boolean, value: Payload = if (flag) Payload(true) else Payload(false)) { consume(value.flag) }

@Composable
fun defaultNamedSource(sourceDefault: Int, value: Payload = payload()) {
    if (sourceDefault and 1 == 0) consume(value.flag) else consume(false)
}

@Composable
fun nullableDefault(value: String? = null) { if (value == null) consume(true) else consume(false) }

@Composable
fun wideParameterDefault(seed: Long, value: Payload = payload()) { if (seed > 0L) consume(value.flag) else consume(false) }

@Composable
private fun consume(value: Boolean) { if (value) Unit else Unit }

fun produced(factory: () -> Int) = Payload(factory() > 0)

@Composable
fun factoryDefault(flag: Boolean, value: Payload = produced { if (flag) 11 else 22 }) { consume(value.flag) }

@Composable
fun manyParameters(p0: Int, p1: Int, p2: Int, p3: Int, p4: Int, p5: Int, p6: Int, p7: Int, p8: Int, p9: Int, p10: Int = 42) {
    if (p0 and 1 == 0) consume(true) else consume(false)
}

interface DefaultArgumentOperations {
    fun read(flag: Boolean, seed: Long = if (flag) 1L else 2L): Long
    fun close(seed: Double = 1.0)
}

class PropertyCases(val count: Int, var isReady: Boolean, val wide: Long, val text: String?) {
    val doubled: Int get() = count * 2
    var bounded: Int = 0
        set(value) { field = if (value > 0) value else 0 }

    fun getOther(): Int = count
}

val topLevelProperty: Int = 42
