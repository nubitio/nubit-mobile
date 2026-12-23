package io.nubit.mobile.core

/**
 * What the user's role allows, as the backend grants it (`module.action` keys; [ALL] for an administrator).
 *
 * The app only hides what a role cannot use; the backend is what refuses it. That is why [Unknown], a server that
 * does not send permissions, allows everything.
 */
public class Permissions private constructor(private val keys: Set<String>?) {
    public val known: Boolean get() = keys != null

    public fun can(permission: String): Boolean = keys == null || ALL in keys || permission in keys

    public fun canAny(vararg permissions: String): Boolean = permissions.any(::can)

    /** The keys, to store them; null for [Unknown]. */
    public fun toList(): List<String>? = keys?.sorted()

    override fun equals(other: Any?): Boolean = other is Permissions && other.keys == keys

    override fun hashCode(): Int = keys.hashCode()

    override fun toString(): String = "Permissions(${keys ?: "unknown"})"

    public companion object {
        public const val ALL: String = "*"
        public val Unknown: Permissions = Permissions(null)

        public fun of(keys: Collection<String>?): Permissions = if (keys == null) Unknown else Permissions(keys.toSet())
    }
}
