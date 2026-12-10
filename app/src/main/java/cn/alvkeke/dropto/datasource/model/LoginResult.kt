package cn.alvkeke.dropto.datasource.model

/**
 * The outcome of an authentication, shared by every data source so the runtime layer can dispatch
 * by domain without knowing which source answered.
 */
sealed interface LoginResult {

    /** [profile] is null when the source does not keep the data of the account on this device. */
    data class Success(val profile: UserRecord?) : LoginResult

    /** The id or the address can not be used on this data source at all. */
    data object InvalidInput : LoginResult

    /** No such account, or the credential does not match it, the two are not told apart. */
    data object InvalidCredentials : LoginResult

    /** The source could not be reached, e.g. a server that is down or an address that is wrong. */
    data object Unreachable : LoginResult

    /** The source could not answer, e.g. the account database could not be read. */
    data object Failure : LoginResult
}
