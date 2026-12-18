package com.worxbend.zephyr

import com.worxbend.zephyr.data.SdkmanRepository
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Builds reflective [SdkmanRepository] doubles and records the calls they did not expect. View models turn
 * repository failures into UI state, so a double that only throws cannot fail a test: [reject] records the call
 * first, and tests assert [unexpectedCalls] stays empty.
 */
internal class RepositoryCallLog {
    private val unexpected = CopyOnWriteArrayList<String>()

    val unexpectedCalls: List<String> get() = unexpected.toList()

    /**
     * A double replying through [answer], which must call [reject] for any repository method the test does not
     * expect. Object methods are answered by identity, so logging and collections never reach [answer].
     */
    fun repository(answer: (method: String, args: Array<out Any?>) -> Any?): SdkmanRepository =
        Proxy.newProxyInstance(
            SdkmanRepository::class.java.classLoader,
            arrayOf(SdkmanRepository::class.java),
        ) { proxy, method, args ->
            if (method.declaringClass == Any::class.java) {
                when (method.name) {
                    "equals" -> proxy === args?.singleOrNull()
                    "hashCode" -> System.identityHashCode(proxy)
                    else -> "SdkmanRepository test double"
                }
            } else {
                answer(method.name, args.orEmpty())
            }
        } as SdkmanRepository

    fun reject(method: String): Nothing {
        unexpected += method
        error("Unexpected repository call: $method")
    }
}
