package cn.alvkeke.dropto.runtime.model

data class User(
    /** null while the account only lives on this device, the address of a server otherwise. */
    val domain: String?,
    val id: String,
    var name: String? = null,
    var avatar: String? = null,
) {

    val hasRemote: Boolean get() = domain != null

    /** `<id>@<domain>`, an account without a domain has no domain part at all. */
    val fullUserId: String get() = if (domain == null) id else "$id@$domain"

    companion object {

        const val DEFAULT_LOCAL_USER_ID: String = "default"
        const val DEFAULT_LOCAL_USER_PWD: String = ""

        val LOCAL: User = User(null, DEFAULT_LOCAL_USER_ID, "Local User")

        private val ID_PATTERN = Regex("^[A-Za-z0-9_]{6,10}$")
        fun isValidId(id: String): Boolean = ID_PATTERN.matches(id)
    }
}
