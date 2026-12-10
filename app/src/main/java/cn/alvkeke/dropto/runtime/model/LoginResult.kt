package cn.alvkeke.dropto.runtime.model

/**
 * The outcome of a login as the UI sees it, every data source result is folded into one of these.
 * The text of a failure is a resource of the UI layer, the runtime layer never formats it.
 */
enum class LoginResult {
    SUCCESS,
    INVALID_INPUT,
    INVALID_CREDENTIALS,
    UNREACHABLE,
    FAILED,
}
