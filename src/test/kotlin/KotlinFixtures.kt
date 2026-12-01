package io.github.andyrub18

// Kotlin classes whose properties look different in bytecode than in source: the names, kinds and visibilities
// the appender must recognise without kotlin-reflect

/** Property names that a getter-based reading would get wrong, plus members that must never be stored. */
class KotlinNaming(val isActive: Boolean, val xCoord: Int, val URL: String, val isName: String, val issue: String) {
    val computed: String get() = "c-$xCoord"
    internal val hidden = "h"
    @Suppress("unused") private val secret = "s"
    @JvmField val jvmField = "j"
    var counter: Int = 1
        private set
    lateinit var late: String
    val lazyValue by lazy { "lz" }

    // Functions, not properties: never called
    fun isExpired(): Boolean = true.also { functionCalls++ }
    fun getTotal(): Int = 42.also { functionCalls++ }

    companion object {
        var functionCalls = 0
        const val CONST = 7
        val companionProp = "cp"
    }
}

open class KotlinBase {
    val inherited = "i"
    open val overridable = "base"
}

class KotlinChild : KotlinBase() {
    val own = "o"
    override val overridable = "child"
}

interface KotlinLabelled {
    val label: String get() = "L"
}

class KotlinWithInterface : KotlinLabelled

object KotlinSingleton {
    val name = "single"
    const val CONST = 1
}

class KotlinDeclined(val code: Int) : RuntimeException("card declined")

@JvmInline
value class Money(val cents: Long)

class KotlinWithValue(val price: Money, val note: String?)

// Private to this file: not public in bytecode, so its getters need setAccessible
private class KotlinPrivate(val p: String)

fun privateKotlinObject(): Any = KotlinPrivate("pp")
