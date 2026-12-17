package cn.alvkeke.dropto.runtime

import android.annotation.SuppressLint
import android.content.Context
import android.util.Log
import cn.alvkeke.dropto.datasource.DataSourceManager
import cn.alvkeke.dropto.datasource.model.ID_NOT_ASSIGNED
import cn.alvkeke.dropto.datasource.model.LegacyMigration
import cn.alvkeke.dropto.datasource.model.LoginResult as DataSourceLoginResult
import cn.alvkeke.dropto.runtime.model.Category
import cn.alvkeke.dropto.runtime.model.LoginResult
import cn.alvkeke.dropto.runtime.model.NoteItem
import cn.alvkeke.dropto.runtime.model.User
import cn.alvkeke.dropto.service.CoreService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * The only entry point to the data of the app, every query and write task goes through here.
 * It owns the runtime data the UI observes, drives the data source, and translates between the
 * records and the runtime models, so business code never touches a data source, its SQL
 * extensions or [CoreService] directly.
 */
object DataManager {

    const val TAG: String = "DataManager"

    private lateinit var appContext: Context

    private lateinit var dataSources: DataSourceManager

    /** Called once from the application, operations may outlive the UI that asked for them. */
    fun init(context: Context) {
        appContext = context.applicationContext
        dataSources = DataSourceManager(appContext)
    }

    // the seam where the background sync will be driven from
    @Suppress("unused")
    var coreService: CoreService? = null

    val currentUser: User?
        get() {
            val record = dataSources.activeUser ?: return null
            return User(dataSources.activeDomain, record.userId, record.displayName)
        }

    private const val PREFERENCE_NAME = "active_user"
    private const val KEY_USER_DOMAIN = "active_user_domain"
    private const val KEY_USER_ID = "active_user_id"
    private const val KEY_USER_CREDENTIAL = "active_user_credential"

    private fun userPreference() =
        appContext.getSharedPreferences(PREFERENCE_NAME, Context.MODE_PRIVATE)

    private suspend fun postLogin(user: User, credential: String?): LoginResult {
        if (!saveActiveUser(user, credential)) {
            // the data source already took it, this device must not keep it either
            dataSources.logout()
            return LoginResult.FAILED
        }

        Log.i(TAG, "User logged in: ${user.fullUserId}")
        return LoginResult.SUCCESS
    }

    suspend fun login(user: User, credential: String?): LoginResult = withContext(Dispatchers.IO) {
        when (dataSources.login(user.domain, user.id, credential)) {
            is DataSourceLoginResult.Success -> postLogin(user, credential)
            DataSourceLoginResult.InvalidInput -> LoginResult.INVALID_INPUT
            DataSourceLoginResult.InvalidCredentials -> LoginResult.INVALID_CREDENTIALS
            DataSourceLoginResult.Unreachable -> LoginResult.UNREACHABLE
            DataSourceLoginResult.Failure -> LoginResult.FAILED
        }
    }

    // login from saved active user/profile, still allow open local database with network issue
    suspend fun tryLoginActiveUser(): Boolean = withContext(Dispatchers.IO) {
        val user = loadActiveUser() ?: return@withContext false
        val credential = loadActiveCredential()

        when (dataSources.login(user.domain, user.id, credential, allowNetworkError = true)) {
            is DataSourceLoginResult.Success -> {
                // the preference already holds this account, don't save it again
                Log.i(TAG, "Restored the saved account: ${user.fullUserId}")
                true
            }

            DataSourceLoginResult.InvalidInput,
            DataSourceLoginResult.InvalidCredentials -> {
                Log.i(TAG, "The saved account was rejected: ${user.fullUserId}")
                logout()
                false
            }

            DataSourceLoginResult.Unreachable,
            DataSourceLoginResult.Failure -> {
                // a server that stays silent must not cost the account, its cache is still usable
                if (!user.hasRemote) return@withContext false
                Log.i(TAG, "Signed in offline: ${user.fullUserId}")
                true
            }
        }
    }

    private suspend fun loadActiveUser(): User? = withContext(Dispatchers.IO) {
        val prefs = userPreference()
        val userId = prefs.getString(KEY_USER_ID, null) ?: return@withContext null

        User(prefs.getString(KEY_USER_DOMAIN, null), userId)
    }

    /** The credential saved with the account, null when the account has none. */
    private suspend fun loadActiveCredential(): String? = withContext(Dispatchers.IO) {
        userPreference().getString(KEY_USER_CREDENTIAL, null)
    }

    /** @return false when the preference could not be written, the account is not claimed then */
    @SuppressLint("UseKtx")
    private suspend fun saveActiveUser(user: User, credential: String?): Boolean =
        withContext(Dispatchers.IO) {
            val editor = userPreference().edit().putString(KEY_USER_ID, user.id)
            // a null domain removes the key, an account of this device has none
            if (user.domain == null) {
                editor.remove(KEY_USER_DOMAIN)
            } else {
                editor.putString(KEY_USER_DOMAIN, user.domain)
            }
            if (credential == null) {
                editor.remove(KEY_USER_CREDENTIAL)
            } else {
                editor.putString(KEY_USER_CREDENTIAL, credential)
            }

            // commit, the next start reads this back to log the same account in by itself
            val saved = editor.commit()
            if (!saved) Log.e(TAG, "Failed to save the active user: ${user.fullUserId}")
            saved
        }

    private suspend fun clearActiveUser(): Boolean = withContext(Dispatchers.IO) {
        val cleared = userPreference().edit()
            .remove(KEY_USER_DOMAIN)
            .remove(KEY_USER_ID)
            .remove(KEY_USER_CREDENTIAL)
            .commit()
        if (!cleared) Log.e(TAG, "Failed to clear the active user")
        cleared
    }

    suspend fun logout(): Boolean = withContext(Dispatchers.IO) {
        if (!clearActiveUser()) return@withContext false

        dataSources.logout()
        Log.i(TAG, "User logged out")
        true
    }

    suspend fun updateActiveUserName(name: String?): Boolean = withContext(Dispatchers.IO) {
        if (name.isNullOrEmpty()) {
            Log.i(TAG, "Invalid name")
            return@withContext false
        }
        val record = dataSources.activeUser ?: return@withContext false
        val updated = dataSources.updateProfile(record.copy(nickname = name))
        if (!updated) {
            Log.e(TAG, "Failed to update the name of ${record.userId}")
            return@withContext false
        }
        true
    }

    // TODO: only Local user available now, implement network user in feature
    suspend fun registerUser(user: User, password: String): Boolean {
        if (!isLocalUser(user)) return false
        return dataSources.createUser(user.toRecord(), password)
    }

    /** Exposed for the forms, which want to report an unusable id before asking for a password. */
    fun isValidLocalUserId(id: String): Boolean = dataSources.isValidUserId(id)

    /** The domain rules of this device, only the local accounts can be registered here. */
    private fun isLocalUser(user: User): Boolean =
        user.domain == null && dataSources.isValidUserId(user.id)

    @JvmStatic
    var categories: ArrayList<Category> = ArrayList()
        private set

    @JvmStatic
    fun findCategory(id: Long): Category? {
        for (c in categories) {
            if (c.id == id) return c
        }
        return null
    }

    private val taskScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val listeners = ArrayList<DataManagerListener>()

    fun addTaskListener(listener: DataManagerListener) {
        listeners.add(listener)
    }

    fun delTaskListener(listener: DataManagerListener) {
        listeners.remove(listener)
    }

    // results go to the main thread, so the listeners may touch the UI right away
    private suspend fun dispatchResult(block: (DataManagerListener) -> Unit) {
        withContext(Dispatchers.Main) {
            listeners.forEach { block(it) }
        }
    }

    fun prepareDatabase() {
        dataSources.prepare()
    }

    @Suppress("unused")
    fun destroyDatabase() {
        dataSources.destroy()
    }

    suspend fun migrateLegacyDatabase() = withContext(Dispatchers.IO) {
        // the notes of the old layout only belong to the local user, they land in its database
        when (dataSources.migrateLegacy(User.LOCAL.id)) {
            LegacyMigration.NO_LEGACY,
            LegacyMigration.FAILED -> return@withContext
            LegacyMigration.ALREADY_MIGRATED,
            LegacyMigration.COPIED -> addDefaultLocalUser()
        }
    }

    /** The migrated notes belong to the default user, that account has to exist and be active. */
    private suspend fun addDefaultLocalUser() {
        val created = dataSources.createUser(
            User.LOCAL.toRecord(), User.DEFAULT_LOCAL_USER_PWD
        )
        // the account was just created, checking existence is enough to claim it
        if (created) login(User.LOCAL, null)
    }

    fun legacyDatabaseFile(): File? = dataSources.legacyFile()

    /** Same as [prepareDatabaseForExport], for the database left behind by the migration. */
    suspend fun prepareLegacyDatabaseForExport(): File? = withContext(Dispatchers.IO) {
        dataSources.prepareLegacyExport()
    }

    suspend fun deleteLegacyDatabase() = withContext(Dispatchers.IO) {
        dataSources.deleteLegacy()
    }

    @JvmStatic
    fun loadCategories(): ArrayList<Category> {
        // loading replaces the runtime list, callers may reload after the activity was recreated
        categories.clear()
        try {
            categories.addAll(dataSources.loadCategories().map { it.toRuntime() })
        } catch (e: Exception) {
            Log.e(TAG, "Failed to retrieve category data from database: $e")
        }
        return categories
    }

    @JvmStatic
    fun loadCategoryNotes(category: Category): Boolean {
        if (category.isInitialized)
            return true

        try {
            category.noteItems.addAll(dataSources.loadNotes(category.id).map { it.toRuntime() })
            category.isInitialized = true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to load notes for category, $e")
            e.printStackTrace()
            return false
        }
        return true
    }

    fun getReactionList(): MutableList<String> {
        return try {
            dataSources.loadReactions().toMutableList()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to get reaction list: $e")
            mutableListOf()
        }
    }

    fun createCategory(category: Category) {
        taskScope.launch {
            val result = doCreateCategory(category)
            dispatchResult { it.onCategoryCreated(result, category) }
        }
    }

    fun removeCategory(category: Category) {
        taskScope.launch {
            val result = doRemoveCategory(category)
            dispatchResult { it.onCategoryRemoved(result, category) }
        }
    }

    fun updateCategory(category: Category) {
        taskScope.launch {
            val result = doUpdateCategory(category)
            dispatchResult { it.onCategoryUpdated(result, category) }
        }
    }

    fun reorderCategory(categories: List<Category>) {
        taskScope.launch { doReorderCategories(categories) }
    }

    fun createNote(note: NoteItem) {
        taskScope.launch {
            val result = doCreateNote(note)
            dispatchResult { it.onNoteCreated(result, note) }
        }
    }

    fun removeNote(note: NoteItem) {
        taskScope.launch {
            val result = doRemoveNote(note) ?: return@launch
            dispatchResult { it.onNoteRemoved(result, note) }
        }
    }

    fun restoreNote(note: NoteItem) {
        taskScope.launch {
            val result = doRestoreNote(note) ?: return@launch
            dispatchResult { it.onNoteRestored(result, note) }
        }
    }

    fun updateNote(newItem: NoteItem) {
        taskScope.launch {
            val result = doUpdateNote(newItem) ?: return@launch
            dispatchResult { it.onNoteUpdated(result, newItem) }
        }
    }

    fun saveReactionList(reactions: List<String>) {
        taskScope.launch { doSaveReactionList(reactions) }
    }

    private suspend fun doCreateCategory(category: Category): Int {
        return try {
            val id = dataSources.insertCategory(category.toRecord())
            if (id == ID_NOT_ASSIGNED) {
                Log.e(TAG, "Failed to add new category to database")
                return -1
            }
            category.id = id
            categories.add(category)
            categories.indexOf(category)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to add new category to database: $e")
            -1
        }
    }

    private fun doRemoveCategory(category: Category): Int {
        val index = categories.indexOf(category)
        if (index == -1) {
            Log.i(TAG, "category not exist in list, abort")
            return -1
        }
        return try {
            // the store removes the notes of the category along with it
            if (0 == dataSources.deleteCategory(category.id)) {
                Log.e(TAG, "no category row be deleted in database")
            }
            categories.remove(category)
            index
        } catch (e: Exception) {
            Log.e(TAG, "Failed to remove category with id ${category.id}: $e")
            -1
        }
    }

    private fun doUpdateCategory(category: Category): Int {
        val index = categories.indexOf(category)
        if (index == -1) {
            Log.i(TAG, "category not exist in list, abort")
            return -1
        }
        return try {
            if (0 == dataSources.updateCategory(category.toRecord())) {
                Log.e(TAG, "no category row be updated")
            }
            index
        } catch (e: Exception) {
            Log.e(TAG, "Failed to modify Category: $e")
            -1
        }
    }

    private fun doReorderCategories(categories: List<Category>): Boolean {
        return try {
            dataSources.reorderCategories(categories.map { it.id })
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to reorder categories: $e")
            false
        }
    }

    /** @return index of the new note, -1 when it could not be created */
    private fun doCreateNote(note: NoteItem): Int {
        val category = findCategory(note.categoryId)
        if (category == null) {
            Log.e(TAG, "Failed to find category with id ${note.categoryId}")
            return -1
        }

        note.categoryId = category.id
        try {
            note.id = dataSources.insertNote(note.toRecord())
        } catch (e: Exception) {
            Log.e(TAG, "Failed to add new item to database!", e)
            return -1
        }

        if (!category.isInitialized) {
            Log.i(TAG, "category not initialized, not add new item in the list")
            return -1
        }
        return category.addNoteItem(note)
    }

    /** @return index of the removed note, -1 on failure, null when the note is not known here */
    private fun doRemoveNote(note: NoteItem): Int? {
        val category = findCategory(note.categoryId)
        if (category == null) {
            Log.e(TAG, "Failed to find category with id ${note.categoryId}")
            return null
        }
        val index = category.indexNoteItem(note)
        if (index == -1) return null

        return try {
            if (0 == dataSources.setNoteDeleted(note.id, true)) Log.e(TAG, "no row be deleted")
            // TODO: need to think how to treat the deleted item, mark it as deleted now
            note.isDeleted = true
            index
        } catch (e: Exception) {
            Log.e(TAG, "Failed to remove item with id ${note.id}: $e")
            -1
        }
    }

    /** @return index of the restored note, -1 on failure, null when the note is not known here */
    private fun doRestoreNote(note: NoteItem): Int? {
        val category = findCategory(note.categoryId)
        if (category == null) {
            Log.e(TAG, "Failed to find category with id ${note.categoryId}")
            return null
        }
        val index = category.indexNoteItem(note)
        if (index == -1) return null

        return try {
            if (0 == dataSources.setNoteDeleted(note.id, false)) {
                Log.e(TAG, "no row be restored in database")
            }
            note.isDeleted = false
            index
        } catch (e: Exception) {
            Log.e(TAG, "Failed to restore item with id ${note.id}: $e")
            -1
        }
    }

    /** @return index of the updated note, -1 on failure, null when the note is not known here */
    private fun doUpdateNote(newItem: NoteItem): Int? {
        val category = findCategory(newItem.categoryId)
        if (category == null) {
            Log.e(TAG, "Failed to find category with id ${newItem.categoryId}")
            return null
        }
        val oldItem = category.findNoteItem(newItem.id)
        if (oldItem == null) {
            Log.e(TAG, "Failed to get note item with id ${newItem.id}")
            return null
        }

        val index = category.indexNoteItem(oldItem)
        newItem.id = oldItem.id
        return try {
            val updated = dataSources.updateNote(newItem.toRecord())
            if (0 == updated) {
                Log.i(TAG, "no item was updated")
                -1
            } else {
                oldItem.updateFrom(newItem)
                index
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to update note item in database: $e")
            -1
        }
    }

    private fun doSaveReactionList(reactions: List<String>) {
        try {
            dataSources.saveReactions(reactions)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save reaction list: $e")
        }
    }

    /**
     * Merge the WAL content back into the database file, so a copy of the file taken afterwards is
     * complete.
     */
    suspend fun prepareDatabaseForExport(): File = withContext(Dispatchers.IO) {
        dataSources.exportFile()
    }
}
