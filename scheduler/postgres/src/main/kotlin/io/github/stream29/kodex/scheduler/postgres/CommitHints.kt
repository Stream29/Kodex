package io.github.stream29.kodex.scheduler.postgres

import org.jetbrains.exposed.v1.core.Key
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction

/** A finite topic, never a row or an authorization decision. */
public interface CommitHint

public enum class JobHint : CommitHint { Ready, Dead }

private val hintsKey = Key<CommitHints>()

public const val MaxBoundedHintKeys: Int = 256
public const val ScheduleCatalogHintPrefix: String = "sc:"

/** Independent bounded key topic (<=256 distinct keys); overflow collapses only this topic. */
public class BoundedKeyHints(public val maxKeys: Int = MaxBoundedHintKeys) {
    private val items = mutableSetOf<String>()
    public val keys: Set<String> get() = items
    public var overflow: Boolean = false
        private set
    public val isEmpty: Boolean get() = items.isEmpty() && !overflow

    public fun add(key: String?) {
        if (overflow) return
        if (key == null || (items.add(key) && items.size > maxKeys)) {
            items.clear()
            overflow = true
        }
    }

    public fun merge(other: BoundedKeyHints) {
        if (other.overflow) add(null) else other.items.forEach(::add)
    }
}

/** Owned by a single top-level attempt. Discard on failure; never commit or roll back inside [collect]. */
public class CommitHints {
    private val topics = mutableSetOf<CommitHint>()
    private val keys = mutableSetOf<String>()
    public val fixed: Set<CommitHint> get() = topics
    public val routingKeys: Set<String> get() = keys
    public var refreshAll: Boolean = false
        private set
    public val catalog: BoundedKeyHints = BoundedKeyHints()

    public fun add(topic: CommitHint) {
        topics.add(topic)
    }

    /** Null collapses the entire keyed part, not the independent fixed topics. */
    public fun addKey(key: String?) {
        if (!refreshAll && (key == null || (keys.add(key) && keys.size > MaxBoundedHintKeys))) {
            keys.clear()
            refreshAll = true
        }
    }

    /** Independent scoped catalog topic; never shares overflow state with [routingKeys]. */
    public fun addCatalogKey(key: String?) {
        catalog.add(key)
    }

    public fun merge(other: CommitHints) {
        topics.addAll(other.fixed)
        if (other.refreshAll) addKey(null) else other.routingKeys.forEach(::addKey)
        catalog.merge(other.catalog)
    }

    public fun <T> collect(tx: JdbcTransaction, block: JdbcTransaction.() -> T): T {
        check(tx.getUserData(hintsKey) == null)
        tx.putUserData(hintsKey, this)
        return try {
            tx.block()
        } finally {
            tx.removeUserData(hintsKey)
        }
    }
}

public fun JdbcTransaction.hintAfterCommit(topic: CommitHint) {
    getUserData(hintsKey)?.add(topic)
}

public fun JdbcTransaction.hintKeyAfterCommit(key: () -> String) {
    getUserData(hintsKey)?.addKey(key())
}

public fun JdbcTransaction.hintCatalogAfterCommit(key: String?) {
    getUserData(hintsKey)?.addCatalogKey(key)
}
