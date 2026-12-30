package io.nekohasekai.sfa.database.preference

import androidx.preference.PreferenceDataStore
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@Suppress("MemberVisibilityCanBePrivate", "unused")
open class RoomPreferenceDataStore(private val kvPairDao: KeyValueEntity.Dao) : PreferenceDataStore() {
    // Settings are read from the Compose hot path and the service start path; every read
    // used to run a synchronous SQLite query even when the value never changes. The app has
    // a single process (no android:process in the manifest), so the whole table is preloaded
    // once and updated write-through in memory. All DAO calls run on a dedicated thread so
    // Room's main-thread guard does not have to be disabled for the app.
    private val cacheLock = Any()
    private val cache = HashMap<String, KeyValueEntity?>()
    private val dbExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, DB_THREAD_NAME).apply { isDaemon = true }
    }

    init {
        val preload = dbExecutor.submit {
            val entities = kvPairDao.all()
            synchronized(cacheLock) {
                cache.clear()
                entities.forEach { entity -> cache[entity.key] = entity }
            }
        }
        try {
            preload.get(5, TimeUnit.SECONDS)
        } catch (error: ExecutionException) {
            throw (error.cause ?: error)
        }
    }

    private fun cached(key: String): KeyValueEntity? = synchronized(cacheLock) { cache[key] }

    private fun runDb(block: () -> Unit) {
        if (Thread.currentThread().name == DB_THREAD_NAME) {
            block()
            return
        }
        try {
            dbExecutor.submit(block).get()
        } catch (error: ExecutionException) {
            throw (error.cause ?: error)
        }
    }

    private fun write(entity: KeyValueEntity) {
        synchronized(cacheLock) { cache[entity.key] = entity }
        runDb { kvPairDao.put(entity) }
    }

    fun getBoolean(key: String) = cached(key)?.boolean

    fun getFloat(key: String) = cached(key)?.float

    fun getInt(key: String) = cached(key)?.long?.toInt()

    fun getLong(key: String) = cached(key)?.long

    fun getString(key: String) = cached(key)?.string

    fun getStringSet(key: String) = cached(key)?.stringSet

    fun reset() {
        runDb { kvPairDao.reset() }
        synchronized(cacheLock) { cache.clear() }
    }

    override fun getBoolean(key: String, defValue: Boolean) = getBoolean(key) ?: defValue

    override fun getFloat(key: String, defValue: Float) = getFloat(key) ?: defValue

    override fun getInt(key: String, defValue: Int) = getInt(key) ?: defValue

    override fun getLong(key: String, defValue: Long) = getLong(key) ?: defValue

    override fun getString(key: String, defValue: String?) = getString(key) ?: defValue

    override fun getStringSet(key: String, defValue: MutableSet<String>?) = getStringSet(key) ?: defValue

    fun putBoolean(key: String, value: Boolean?) = if (value == null) remove(key) else putBoolean(key, value)

    fun putFloat(key: String, value: Float?) = if (value == null) remove(key) else putFloat(key, value)

    fun putInt(key: String, value: Int?) = if (value == null) remove(key) else putLong(key, value.toLong())

    fun putLong(key: String, value: Long?) = if (value == null) remove(key) else putLong(key, value)

    override fun putBoolean(key: String, value: Boolean) {
        write(KeyValueEntity(key).put(value))
        fireChangeListener(key)
    }

    override fun putFloat(key: String, value: Float) {
        write(KeyValueEntity(key).put(value))
        fireChangeListener(key)
    }

    override fun putInt(key: String, value: Int) {
        write(KeyValueEntity(key).put(value.toLong()))
        fireChangeListener(key)
    }

    override fun putLong(key: String, value: Long) {
        write(KeyValueEntity(key).put(value))
        fireChangeListener(key)
    }

    override fun putString(key: String, value: String?) = if (value == null) {
        remove(key)
    } else {
        write(KeyValueEntity(key).put(value))
        fireChangeListener(key)
    }

    override fun putStringSet(key: String, values: MutableSet<String>?) = if (values == null) {
        remove(key)
    } else {
        write(KeyValueEntity(key).put(values))
        fireChangeListener(key)
    }

    fun remove(key: String) {
        runDb { kvPairDao.delete(key) }
        synchronized(cacheLock) { cache[key] = null }
        fireChangeListener(key)
    }

    private companion object {
        private const val DB_THREAD_NAME = "settings-db"
    }

    private val listeners = HashSet<OnPreferenceDataStoreChangeListener>()

    private fun fireChangeListener(key: String) {
        val listeners =
            synchronized(listeners) {
                listeners.toList()
            }
        listeners.forEach { it.onPreferenceDataStoreChanged(this, key) }
    }

    fun registerChangeListener(listener: OnPreferenceDataStoreChangeListener) {
        synchronized(listeners) {
            listeners.add(listener)
        }
    }

    fun unregisterChangeListener(listener: OnPreferenceDataStoreChangeListener) {
        synchronized(listeners) {
            listeners.remove(listener)
        }
    }
}
