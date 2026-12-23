package io.nubit.mobile.core

/** A value or a typed error, for operations that fail as part of their normal work. */
public sealed interface Outcome<out T, out E> {
    public data class Success<out T>(val value: T) : Outcome<T, Nothing>
    public data class Failure<out E>(val error: E) : Outcome<Nothing, E>
}

public fun <T> Outcome<T, *>.getOrNull(): T? = (this as? Outcome.Success)?.value

public fun <E> Outcome<*, E>.errorOrNull(): E? = (this as? Outcome.Failure)?.error

public inline fun <T, E, R> Outcome<T, E>.map(transform: (T) -> R): Outcome<R, E> = when (this) {
    is Outcome.Success -> Outcome.Success(transform(value))
    is Outcome.Failure -> this
}

public inline fun <T, E, R> Outcome<T, E>.fold(onSuccess: (T) -> R, onFailure: (E) -> R): R = when (this) {
    is Outcome.Success -> onSuccess(value)
    is Outcome.Failure -> onFailure(error)
}
