package cn.alvkeke.dropto.runtime

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.drawable.Drawable
import android.util.Log
import cn.alvkeke.dropto.R
import cn.alvkeke.dropto.datasource.local.LocalDataSource
import cn.alvkeke.dropto.datasource.model.LoginResult
import cn.alvkeke.dropto.datasource.model.UserRecord
import cn.alvkeke.dropto.runtime.model.Category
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

    private lateinit var localDataSource: LocalDataSource

    /** Called once from the application, operations may outlive the UI that asked for them. */
    fun init(context: Context) {
        appContext = context.applicationContext
        localDataSource = LocalDataSource(appContext)
    }

    // the network side is not implemented yet, this is the seam where it will be driven from
    @Suppress("unused")
    var coreService: CoreService? = null

    var currentUser: User? = null
        private set
    var currentUserAvator: Drawable? = null
        private set

    private suspend fun getUserAvatar(user: User): Drawable? = withContext(Dispatchers.IO) {
        if (user.hasRemote) {
            Log.i(TAG, "Unsupported user domain: ${user.domain}")
            return@withContext null
        }
        appContext.applicationInfo.loadIcon(appContext.packageManager)
    }

    private const val PREFERENCE_NAME = "active_user"
    private const val KEY_USER_ID = "active_user_id"
    private const val KEY_USER_CREDENTIAL = "active_user_credential"

    private fun userPreference() =
        appContext.getSharedPreferences(PREFERENCE_NAME, Context.MODE_PRIVATE)

    suspend fun login(user: User, credential: String?): String? = withContext(Dispatchers.IO) {
        // a null domain is an account of this device, server accounts are not implemented yet
        if (user.hasRemote) {
            Log.i(TAG, "Unsupported user domain: ${user.domain}")
            return@withContext appContext.getString(R.string.string_login_failed)
        }

        when (val result = localDataSource.login(user.id, credential)) {
            is LoginResult.Success -> {
                val profile = result.profile
                user.name = profile?.nickname ?: user.id
                user.avatar = profile?.avatar
                if (!saveActiveUser(user, credential)) {
                    return@withContext appContext.getString(R.string.string_login_failed)
                }

                currentUser = user
                currentUserAvator = getUserAvatar(user)
                Log.i(TAG, "User logged in: ${user.fullUserId}")
                null
            }

            LoginResult.InvalidInput ->
                appContext.getString(R.string.string_login_id_invalid)

            LoginResult.InvalidCredentials ->
                appContext.getString(R.string.string_login_wrong_password)

            LoginResult.Failure ->
                appContext.getString(R.string.string_login_failed)
        }
    }

    suspend fun tryLoginActiveUser(): Boolean = withContext(Dispatchers.IO) {
        val user = loadActiveUser() ?: return@withContext false
        login(user, loadActiveCredential()) == null
    }

    private suspend fun loadActiveUser(): User? = withContext(Dispatchers.IO) {
        val userId = userPreference().getString(KEY_USER_ID, null)
            ?: return@withContext null

        // a saved account only lives on this device as long as no server account exists
        User(null, userId)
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
            .remove(KEY_USER_ID)
            .remove(KEY_USER_CREDENTIAL)
            .commit()
        if (!cleared) Log.e(TAG, "Failed to clear the active user")
        cleared
    }

    suspend fun logout(): Boolean = withContext(Dispatchers.IO) {
        if (!clearActiveUser()) return@withContext false

        currentUser = null
        currentUserAvator = null
        localDataSource.logout()
        Log.i(TAG, "User logged out")
        true
    }

    suspend fun updateActiveUserName(name: String?): Boolean = withContext(Dispatchers.IO) {
        if (name.isNullOrEmpty()) {
            Log.i(TAG, "Invalid name")
            return@withContext false
        }
        val user = currentUser ?: return@withContext false
        val updated = localDataSource.updateProfile(
            UserRecord(userId = user.id, nickname = name, avatar = user.avatar)
        )
        if (!updated) {
            Log.e(TAG, "Failed to update the name of ${user.fullUserId}")
            return@withContext false
        }

        user.name = name
        true
    }

    // TODO: only Local user available now, implement network user in feature
    suspend fun registerUser(user: User, password: String): Boolean {
        if (!isLocalUser(user)) return false
        return localDataSource.createUser(user.toRecord(), password)
    }

    /** Exposed for the forms, which want to report an unusable id before asking for a password. */
    fun isValidLocalUserId(id: String): Boolean = localDataSource.isValidUserId(id)

    /** The domain rules of this device, only the local accounts can be registered here. */
    private fun isLocalUser(user: User): Boolean =
        user.domain == null && localDataSource.isValidUserId(user.id)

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
        localDataSource.prepare()
    }

    @Suppress("unused")
    fun destroyDatabase() {
        localDataSource.destroy()
    }

    suspend fun migrateLegacyDatabase() = withContext(Dispatchers.IO) {
        // the notes of the old layout only belong to the local user, they land in its database
        when (localDataSource.migrateLegacy(User.LOCAL.id)) {
            LocalDataSource.LegacyMigration.NO_LEGACY,
            LocalDataSource.LegacyMigration.FAILED -> return@withContext
            LocalDataSource.LegacyMigration.ALREADY_MIGRATED,
            LocalDataSource.LegacyMigration.COPIED -> addDefaultLocalUser()
        }
    }

    /** The migrated notes belong to the default user, that account has to exist and be active. */
    private suspend fun addDefaultLocalUser() {
        val created = localDataSource.createUser(
            User.LOCAL.toRecord(), User.DEFAULT_LOCAL_USER_PWD
        )
        // the account was just created, checking existence is enough to claim it
        if (created) login(User.LOCAL, null)
    }

    fun legacyDatabaseFile(): File? = localDataSource.legacyFile()

    /** Same as [prepareDatabaseForExport], for the database left behind by the migration. */
    suspend fun prepareLegacyDatabaseForExport(): File? = withContext(Dispatchers.IO) {
        localDataSource.prepareLegacyExport()
    }

    suspend fun deleteLegacyDatabase() = withContext(Dispatchers.IO) {
        localDataSource.deleteLegacy()
    }

    @JvmStatic
    fun loadCategories(): ArrayList<Category> {
        // loading replaces the runtime list, callers may reload after the activity was recreated
        categories.clear()
        try {
            categories.addAll(localDataSource.loadCategories().map { it.toRuntime() })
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
            category.noteItems.addAll(localDataSource.loadNotes(category.id).map { it.toRuntime() })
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
            localDataSource.loadReactions().toMutableList()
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

    private fun doCreateCategory(category: Category): Int {
        return try {
            category.id = localDataSource.insertCategory(category.toRecord())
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
            if (0 == localDataSource.deleteCategory(category.id)) {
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
            if (0 == localDataSource.updateCategory(category.toRecord())) {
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
            localDataSource.reorderCategories(categories.map { it.id })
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
            note.id = localDataSource.insertNote(note.toRecord())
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
            if (0 == localDataSource.setNoteDeleted(note.id, true)) Log.e(TAG, "no row be deleted")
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
            if (0 == localDataSource.setNoteDeleted(note.id, false)) {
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
            val updated = localDataSource.updateNote(newItem.toRecord())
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
            localDataSource.saveReactions(reactions)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save reaction list: $e")
        }
    }

    /**
     * Merge the WAL content back into the database file, so a copy of the file taken afterwards is
     * complete.
     */
    suspend fun prepareDatabaseForExport(): File = withContext(Dispatchers.IO) {
        localDataSource.exportFile()
    }
}
