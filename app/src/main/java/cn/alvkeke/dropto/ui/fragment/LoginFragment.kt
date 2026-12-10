package cn.alvkeke.dropto.ui.fragment

import android.os.Bundle
import android.text.InputFilter
import android.text.method.DigitsKeyListener
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import cn.alvkeke.dropto.R
import cn.alvkeke.dropto.runtime.DataManager
import cn.alvkeke.dropto.runtime.model.LoginResult
import cn.alvkeke.dropto.runtime.model.User
import cn.alvkeke.dropto.ui.activity.LoginActivity
import cn.alvkeke.dropto.ui.component.PasswordInputBox
import kotlinx.coroutines.launch

class LoginFragment : Fragment() {

    private lateinit var domainInput: TextView
    private lateinit var serverAddressLabel: View
    private lateinit var serverAddressInput: EditText
    private lateinit var subtitleText: TextView
    private lateinit var userIdInput: EditText
    private lateinit var passwordInput: PasswordInputBox
    private lateinit var errorText: TextView
    private lateinit var loginButton: View
    private lateinit var createUserLink: View

    private var isServerDomain = false

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        return inflater.inflate(R.layout.fragment_login, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        domainInput = view.findViewById(R.id.login_domain)
        serverAddressLabel = view.findViewById(R.id.login_server_address_label)
        serverAddressInput = view.findViewById(R.id.login_server_address)
        subtitleText = view.findViewById(R.id.login_subtitle)
        userIdInput = view.findViewById(R.id.login_user_id)
        passwordInput = view.findViewById(R.id.login_password)
        errorText = view.findViewById(R.id.login_error)
        loginButton = view.findViewById(R.id.login_button)
        createUserLink = view.findViewById(R.id.login_create_user)

        if (savedInstanceState == null) {
            userIdInput.setText(User.DEFAULT_LOCAL_USER_ID)
        } else {
            isServerDomain = savedInstanceState.getBoolean(STATE_SERVER_DOMAIN, false)
        }
        if (serverAddressInput.text.isNullOrEmpty()) {
            serverAddressInput.setText(DEFAULT_SERVER_ADDRESS)
        }

        domainInput.setOnClickListener { chooseDomain() }
        loginButton.setOnClickListener { login() }
        createUserLink.setOnClickListener {
            (activity as? LoginActivity)?.showRegister()
        }
        passwordInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId != EditorInfo.IME_ACTION_DONE) return@setOnEditorActionListener false
            login()
            true
        }

        applyDomainTypeChange()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_SERVER_DOMAIN, isServerDomain)
    }

    private fun chooseDomain() {
        val options = arrayOf(
            getString(R.string.string_login_domain_local),
            getString(R.string.string_login_domain_server),
        )
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.string_login_domain)
            .setSingleChoiceItems(options, if (isServerDomain) 1 else 0) { dialog, which ->
                isServerDomain = which == 1
                applyDomainTypeChange()
                dialog.dismiss()
            }
            .show()
    }

    private fun applyDomainTypeChange() {
        subtitleText.setText(
            if (isServerDomain) R.string.string_login_subtitle_server
            else R.string.string_login_subtitle
        )
        domainInput.setText(
            if (isServerDomain) R.string.string_login_domain_server
            else R.string.string_login_domain_local
        )
        serverAddressLabel.isVisible = isServerDomain
        serverAddressInput.isVisible = isServerDomain
        // the server has no registration api, its accounts are created over the control socket
        createUserLink.isVisible = !isServerDomain

        userIdInput.keyListener = DigitsKeyListener.getInstance(
            getString(
                if (isServerDomain) R.string.string_server_username_digits
                else R.string.string_user_id_digits
            )
        )
        userIdInput.filters = arrayOf(
            InputFilter.LengthFilter(
                if (isServerDomain) MAX_SERVER_USERNAME_LENGTH else MAX_LOCAL_USER_ID_LENGTH
            )
        )
        errorText.isVisible = false
    }

    private fun login() {
        val domain = if (isServerDomain) serverAddressInput.text.toString().trim() else null
        val user = User(domain, userIdInput.text.toString().trim())
        val password = passwordInput.text

        passwordInput.hideSoftKeyboard()
        errorText.isVisible = false
        loginButton.isEnabled = false

        viewLifecycleOwner.lifecycleScope.launch {
            when (DataManager.login(user, password)) {
                LoginResult.SUCCESS -> (activity as? LoginActivity)?.onLoginSucceeded()
                LoginResult.INVALID_INPUT -> fail(
                    if (domain == null) R.string.string_login_id_invalid
                    else R.string.string_login_account_invalid
                )

                LoginResult.INVALID_CREDENTIALS -> fail(R.string.string_login_wrong_password)
                LoginResult.UNREACHABLE -> fail(R.string.string_login_server_unreachable)
                LoginResult.FAILED -> fail(R.string.string_login_failed)
            }
        }
    }

    private fun fail(message: Int) {
        loginButton.isEnabled = true
        showError(message)
    }

    private fun showError(message: Int) {
        errorText.setText(message)
        errorText.isVisible = true
    }

    companion object {
        private const val STATE_SERVER_DOMAIN = "server_domain"
        private const val DEFAULT_SERVER_ADDRESS = "10.0.0.10:3000"

        private const val MAX_LOCAL_USER_ID_LENGTH = 10
        private const val MAX_SERVER_USERNAME_LENGTH = 64
    }

}
