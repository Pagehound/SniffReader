package codes.noli.sniffreader.data

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

/** One lock per account and book, or per whatever has a name. */
class KeyedMutex {
    private val locks = ConcurrentHashMap<String, Mutex>()
    suspend fun <T> withLock(accountKey: String, bookId: Long, block: suspend () -> T): T = withLock("$accountKey#$bookId", block)
    /** Lock a source's recordings in the same order as pairing, without one stack frame per book. */
    suspend fun <T> withLocks(names: Collection<String>, block: suspend () -> T): T {
        val group = names.toSortedSet().map { locks.getOrPut(it) { Mutex() } }
        var held = 0
        try {
            for (lock in group) {
                lock.lock()
                held++
            }
            return block()
        } finally {
            while (held > 0) group[--held].unlock()
        }
    }

    suspend fun <T> withLock(name: String, block: suspend () -> T): T = locks.getOrPut(name) { Mutex() }.withLock { block() }
}
