package cn.alvkeke.dropto.datasource.remote

import android.util.Log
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

    private data class Session(val id: String, val expiresAt: Long)

    private var session: Session? = null
    private var sessionAccount: String? = null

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

    private suspend fun requestLogin(
        address: String, username: String, password: String
    ): LoginResult = withContext(Dispatchers.IO) {
        val payload = JSONObject()
            .put("username", username)
            .put("password", password)
            .toString()

        val request = try {
            Request.Builder()
                .url(loginUrl(address))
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
        val accepted = parseSession(body)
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
        if (current.expiresAt > System.currentTimeMillis() / 1000) return true

        Log.i(TAG, "The session ${current.id} of $username@$address expired")
        return false
    }

    private fun accountOf(address: String, username: String): String = "$address/$username"

    private fun parseSession(body: String): Session? = try {
        val data = JSONObject(body).getJSONObject("data")
        Session(data.getString("session_id"), data.getLong("expires_at"))
    } catch (e: Exception) {
        Log.e(TAG, "Unexpected login response: $e")
        null
    }

    private fun errorMessage(body: String): String = try {
        JSONObject(body).optString("error", body)
    } catch (e: Exception) {
        body
    }

    private fun loginUrl(address: String): String = "$SCHEME${address.trimEnd('/')}$LOGIN_PATH"

    companion object {
        private const val TAG = "RemoteDataSource"

        // dropto_server has no TLS support, the scheme is fixed here instead of being user input
        private const val SCHEME = "http://"
        private const val LOGIN_PATH = "/api/auth/login"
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
