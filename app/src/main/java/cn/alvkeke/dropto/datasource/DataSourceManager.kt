package cn.alvkeke.dropto.datasource

import android.content.Context
import android.util.Log
import cn.alvkeke.dropto.datasource.local.LocalDataSource
import cn.alvkeke.dropto.datasource.model.CategoryRecord
import cn.alvkeke.dropto.datasource.model.ID_NOT_ASSIGNED
import cn.alvkeke.dropto.datasource.model.LegacyMigration
import cn.alvkeke.dropto.datasource.model.LoginResult
import cn.alvkeke.dropto.datasource.model.NoteRecord
import cn.alvkeke.dropto.datasource.model.UserRecord
import cn.alvkeke.dropto.datasource.remote.RemoteDataSource
import java.io.File
import kotlin.random.Random

class DataSourceManager(context: Context) {

    private val localDataSource = LocalDataSource(context)
    private val remoteDataSource = RemoteDataSource()

    private data class ActiveAccount(val domain: String?, val record: UserRecord)

    private var activeAccount: ActiveAccount? = null
    val activeUser: UserRecord? get() = activeAccount?.record
    val activeDomain: String? get() = activeAccount?.domain

    suspend fun login(
        domain: String?, userId: String, credential: String?, allowNetworkError: Boolean = false
    ): LoginResult {
        if (domain == null) {
            // local login will bindAccount auto when success
            val result = localDataSource.login(userId, credential)
            if (result is LoginResult.Success) acceptAccount(domain, userId, result.profile)
            return result
        }

        val result = remoteDataSource.login(domain, userId, credential)
        when (result) {
            is LoginResult.Success -> {
                // remote account also need a local storage
                localDataSource.bindAccountForRemote(domain, userId)
                acceptAccount(domain, userId, result.profile)
            }

            LoginResult.Unreachable,
            LoginResult.Failure -> {
                if (!allowNetworkError) return result
                localDataSource.bindAccountForRemote(domain, userId)
                acceptAccount(domain, userId, null)
            }

            LoginResult.InvalidInput,
            LoginResult.InvalidCredentials -> Unit
        }
        return result
    }

    private fun acceptAccount(domain: String?, userId: String, profile: UserRecord?) {
        activeAccount = ActiveAccount(domain, profile ?: UserRecord(userId, null, null))
    }

    fun logout() {
        remoteDataSource.logout()
        localDataSource.logout()
        activeAccount = null
    }

    // TODO: implement remote operations

    fun isValidUserId(userId: String): Boolean = localDataSource.isValidUserId(userId)

    suspend fun createUser(record: UserRecord, password: String): Boolean =
        localDataSource.createUser(record, password)

    suspend fun updateProfile(record: UserRecord): Boolean {
        val updated = localDataSource.updateProfile(record)
        if (updated) activeAccount = activeAccount?.copy(record = record)
        return updated
    }

    fun loadCategories(): List<CategoryRecord> = localDataSource.loadCategories()

    /**
     * Store the category on this device first, so it is usable even when the server can not be
     * reached, then push it. When the server reports that the id is taken, the local row is moved
     * to a fresh id and the push is retried a few times.
     * @return the id of the new category, [ID_NOT_ASSIGNED] when it could not be stored
     */
    suspend fun insertCategory(record: CategoryRecord): Long {
        var id = newRecordId()
        val domain = activeDomain
        val local = record.copy(id = id, synced = domain == null)
        if (localDataSource.insertCategory(local) < 0) return ID_NOT_ASSIGNED
        if (domain == null) return id

        var retry = 0
        while (true) {
            val pushResult = try {
                remoteDataSource.insertCategory(local.copy(id = id))
            } catch (e: Exception) {
                Log.e(TAG, "Failed to push category $id to $domain: $e")
                RemoteDataSource.PushResult.FAILED
            }

            when (pushResult) {
                RemoteDataSource.PushResult.SUCCESS -> {
                    localDataSource.setCategorySynced(id, true)
                    return id
                }

                RemoteDataSource.PushResult.CONFLICT -> {
                    if (retry >= MAX_PUSH_RETRIES) {
                        Log.e(TAG, "Category $id still conflicts with the server, giving up")
                        return id
                    }
                    retry++
                    val newId = newRecordId()
                    val rekeyed = try {
                        localDataSource.rekeyCategory(id, newId)
                    } catch (e: Exception) {
                        Log.e(TAG, "Failed to move category $id to $newId: $e")
                        false
                    }
                    if (!rekeyed) {
                        Log.e(TAG, "Category $id stays on the rejected id and unsynced")
                        return id
                    }
                    Log.w(TAG, "Category $id is taken on $domain, retry $retry/$MAX_PUSH_RETRIES as $newId")
                    id = newId
                }

                RemoteDataSource.PushResult.FAILED -> {
                    Log.w(TAG, "Category $id is kept unsynced, the server has not seen it")
                    return id
                }
            }
        }
    }

    fun updateCategory(record: CategoryRecord): Int = localDataSource.updateCategory(record)

    fun deleteCategory(id: Long): Int = localDataSource.deleteCategory(id)

    fun reorderCategories(ids: List<Long>) = localDataSource.reorderCategories(ids)

    fun loadNotes(categoryId: Long): List<NoteRecord> = localDataSource.loadNotes(categoryId)

    fun insertNote(record: NoteRecord): Long = localDataSource.insertNote(record)

    fun updateNote(record: NoteRecord): Int = localDataSource.updateNote(record)

    fun setNoteDeleted(id: Long, deleted: Boolean): Int = localDataSource.setNoteDeleted(id, deleted)

    fun loadReactions(): List<String> = localDataSource.loadReactions()

    fun saveReactions(reactions: List<String>) = localDataSource.saveReactions(reactions)

    fun prepare() = localDataSource.prepare()

    fun destroy() = localDataSource.destroy()

    fun legacyFile(): File? = localDataSource.legacyFile()

    fun exportFile(): File = localDataSource.exportFile()

    fun migrateLegacy(userId: String): LegacyMigration = localDataSource.migrateLegacy(userId)

    fun prepareLegacyExport(): File? = localDataSource.prepareLegacyExport()

    fun deleteLegacy() = localDataSource.deleteLegacy()

    // the category id is made on the client so the local database and the server store the same
    // one; the note still uses the id assigned by the local database for now
    private fun newRecordId(): Long {
        // Snowflake-like layout in a positive 63-bit id: millisecond timestamp in the high bits,
        // random in the low bits, so ids roughly sort by creation time without server coordination
        val timestamp = System.currentTimeMillis()
        val random = Random.nextLong(1L shl ID_RANDOM_BITS)
        return (timestamp shl ID_RANDOM_BITS) or random
    }

    companion object {
        private const val TAG = "DataSourceManager"

        // 42 bits of milliseconds since the epoch leaves 21 bits of random in a signed 63-bit id
        private const val ID_RANDOM_BITS = 21

        // a client id the server already knows is rejected, pick a new one and try again
        private const val MAX_PUSH_RETRIES = 3
    }
}
