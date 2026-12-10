package cn.alvkeke.dropto.datasource

import android.content.Context
import cn.alvkeke.dropto.datasource.local.LocalDataSource
import cn.alvkeke.dropto.datasource.model.CategoryRecord
import cn.alvkeke.dropto.datasource.model.LegacyMigration
import cn.alvkeke.dropto.datasource.model.LoginResult
import cn.alvkeke.dropto.datasource.model.NoteRecord
import cn.alvkeke.dropto.datasource.model.UserRecord
import cn.alvkeke.dropto.datasource.remote.RemoteDataSource
import java.io.File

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

    fun insertCategory(record: CategoryRecord): Long = localDataSource.insertCategory(record)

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
}
