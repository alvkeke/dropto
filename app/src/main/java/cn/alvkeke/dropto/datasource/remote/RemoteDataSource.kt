package cn.alvkeke.dropto.datasource.remote

import android.util.Log
import cn.alvkeke.dropto.datasource.model.CategoryRecord
import cn.alvkeke.dropto.datasource.model.LoginResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

class RemoteDataSource {

    /** The outcome of pushing a record to the server. */
    enum class PushResult {
        SUCCESS,

        /** The id is already used by another record, the caller has to pick a new one. */
        CONFLICT,

        FAILED,
    }

    private data class Session(val id: String, val expiresAt: Long, val address: String)

    internal sealed interface Response {
        data class Ok(val data: JSONObject) : Response
        data class Failed(val status: Int, val error: String? = null) : Response
        data object Unauthorized : Response
    }

    private var session: Session? = null
    private var sessionAccount: String? = null

    private val categoryApi: RemoteCategoryApi by lazy { RemoteCategoryApi(::post) }

    suspend fun login(address: String, username: String, credential: String?): LoginResult {
        if (!isValidAddress(address) || !isValidUsername(username)) {
            Log.i(TAG, "Not a valid server account: $username@$address")
            return LoginResult.InvalidInput
        }

        if (hasValidSession(address, username)) return LoginResult.Success(null)
        if (credential == null) {
            Log.i(TAG, "No credential to sign $username@$address in")
            return LoginResult.InvalidCredentials
        }
        return requestLogin(address, username, credential)
    }

    fun logout() {
        session = null
        sessionAccount = null
    }

    /**
     * Push a category that already exists on this device. The id is chosen on the client and the
     * server only validates it, it never hands a different one back.
     */
    suspend fun insertCategory(record: CategoryRecord, flags: Long = 0L): PushResult =
        categoryApi.create(record, flags)

    /**
     * Template for the remaining remote calls: POST [payload] to [path] with the current session.
     * Only HTTP 401 uses the status code; every other answer is a JSON envelope with `success`
     * and either `data` or `error`.
     */
    private suspend fun post(path: String, payload: JSONObject): Response =
        withContext(Dispatchers.IO) {
            val current = session
            if (current == null || current.expiresAt <= nowSeconds()) {
                Log.i(TAG, "No valid session to call $path")
                return@withContext Response.Unauthorized
            }

            val request = try {
                Request.Builder()
                    .url(requestUrl(current.address, path))
                    .addHeader(SESSION_HEADER, current.id)
                    .post(payload.toString().toRequestBody(JSON))
                    .build()
            } catch (e: IllegalArgumentException) {
                Log.e(TAG, "Invalid server address ${current.address}: $e")
                return@withContext Response.Failed(0, e.message)
            }

            try {
                client.newCall(request).execute().use { response ->
                    if (response.code == 401) {
                        // the server does not know this session anymore, a new login is needed
                        session = null
                        sessionAccount = null
                        return@use Response.Unauthorized
                    }

                    val body = response.body?.string().orEmpty()
                    val json = try {
                        JSONObject(body)
                    } catch (e: Exception) {
                        Log.e(TAG, "Unexpected response for $path (HTTP ${response.code}): $body")
                        return@use Response.Failed(response.code, body)
                    }

                    if (!response.isSuccessful || !json.optBoolean("success")) {
                        val error = json.optString("error").ifEmpty { body }
                        Log.e(TAG, "Server rejected $path (HTTP ${response.code}): $error")
                        return@use Response.Failed(response.code, error)
                    }

                    val data = json.optJSONObject("data")
                    if (data == null) {
                        Log.e(TAG, "Unexpected response for $path: $body")
                        Response.Failed(response.code, "missing data")
                    } else {
                        Response.Ok(data)
                    }
                }
            } catch (e: IOException) {
                Log.e(TAG, "Failed to reach the server for $path: $e")
                Response.Failed(0, e.message)
            }
        }

    private suspend fun requestLogin(
        address: String, username: String, password: String
    ): LoginResult = withContext(Dispatchers.IO) {
        val payload = JSONObject()
            .put("username", username)
            .put("password", password)
            .toString()

        val request = try {
            Request.Builder()
                .url(requestUrl(address, LOGIN_PATH))
                .post(payload.toRequestBody(JSON))
                .build()
        } catch (e: IllegalArgumentException) {
            // url() rejects what the address check lets through, a bad address is not a crash
            Log.e(TAG, "Invalid server address $address: $e")
            return@withContext LoginResult.Unreachable
        }

        try {
            client.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                when {
                    response.code == 401 -> LoginResult.InvalidCredentials
                    !response.isSuccessful -> {
                        Log.e(TAG, "Server answered ${response.code}: ${errorMessage(body)}")
                        LoginResult.Failure
                    }

                    else -> acceptSession(address, username, body)
                }
            }
        } catch (e: IOException) {
            Log.e(TAG, "Failed to reach the server $address: $e")
            LoginResult.Unreachable
        }
    }

    private fun acceptSession(address: String, username: String, body: String): LoginResult {
        val accepted = parseSession(body, address)
        if (accepted == null) {
            Log.e(TAG, "Unexpected login response from $address")
            return LoginResult.Failure
        }

        session = accepted
        sessionAccount = accountOf(address, username)
        return LoginResult.Success(null)
    }

    private fun hasValidSession(address: String, username: String): Boolean {
        val current = session ?: return false
        if (sessionAccount != accountOf(address, username)) return false
        if (current.expiresAt > nowSeconds()) return true

        Log.i(TAG, "The session ${current.id} of $username@$address expired")
        return false
    }

    private fun accountOf(address: String, username: String): String = "$address/$username"

    private fun parseSession(body: String, address: String): Session? = try {
        val data = JSONObject(body).getJSONObject("data")
        Session(data.getString("session_id"), data.getLong("expires_at"), address)
    } catch (e: Exception) {
        Log.e(TAG, "Unexpected login response: $e")
        null
    }

    private fun errorMessage(body: String): String = try {
        JSONObject(body).optString("error", body)
    } catch (e: Exception) {
        body
    }

    private fun requestUrl(address: String, path: String): String =
        "$SCHEME${address.trimEnd('/')}$path"

    private fun nowSeconds(): Long = System.currentTimeMillis() / 1000

    companion object {
        private const val TAG = "RemoteDataSource"

        // dropto_server has no TLS support, the scheme is fixed here instead of being user input
        private const val SCHEME = "http://"
        private const val LOGIN_PATH = "/api/auth/login"
        private const val SESSION_HEADER = "x-session-id"
        private const val MAX_USERNAME_LENGTH = 64

        // `host` or `host:port`, the address becomes a part of the folder holding the account data
        private val ADDRESS_PATTERN = Regex("^[A-Za-z0-9.\\-]+(:[0-9]{1,5})?$")

        private fun isValidAddress(address: String): Boolean {
            if (!ADDRESS_PATTERN.matches(address)) return false

            val port = address.substringAfter(':', "").toIntOrNull() ?: return true
            return port in 1..65535
        }

        // the name becomes a part of that folder too, so a path separator can not be allowed
        private fun isValidUsername(username: String): Boolean =
            username.isNotEmpty() && username.length <= MAX_USERNAME_LENGTH &&
                username != "." && username != ".." &&
                username.none { it == '/' || it.isISOControl() }

        private val JSON = "application/json; charset=utf-8".toMediaType()

        private val client: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.SECONDS)
                .build()
        }
    }
}
