package com.scroop.app.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.scroop.app.nostr.Keys
import com.scroop.app.nostr.Nip19
import com.scroop.app.nostr.Nip49
import com.scroop.app.nostr.hexToByteArray
import com.scroop.app.nostr.toHex
import com.scroop.app.nostr.wipe
import com.scroop.app.repo.AccountInfo
import com.scroop.app.repo.FiatPreferences
import com.scroop.app.repo.KeyRepository
import com.scroop.app.repo.SignUpExit
import com.scroop.app.repo.SigningMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Reduces a typed, pasted, or scanned key to the form [AuthViewModel.logIn] matches on:
 * no whitespace, no `nostr:` scheme, and lowercase if a QR code spelled it in capitals.
 */
internal fun normalizeKeyInput(raw: String): String {
    val trimmed = raw.trim()
    val key = if (trimmed.startsWith("nostr:", ignoreCase = true)) trimmed.substring("nostr:".length) else trimmed
    return if (key.none { it in 'a'..'z' }) key.lowercase() else key
}

class AuthViewModel(app: Application) : AndroidViewModel(app) {
    val keyRepo = KeyRepository(app)

    private val _nsecInput = MutableStateFlow("")
    val nsecInput: StateFlow<String> = _nsecInput

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error

    private val _npub = MutableStateFlow<String?>(keyRepo.getNpub())
    val npub: StateFlow<String?> = _npub

    private val _signingMode = MutableStateFlow(if (keyRepo.isLoggedIn()) keyRepo.getSigningMode() else null)
    val signingModeFlow: StateFlow<SigningMode?> = _signingMode

    /** An `ncryptsec1…` waiting for its password. The login screen prompts while this is set. */
    private val _pendingNcryptsec = MutableStateFlow<String?>(null)
    val pendingNcryptsec: StateFlow<String?> = _pendingNcryptsec

    private val _unlockingNcryptsec = MutableStateFlow(false)
    val unlockingNcryptsec: StateFlow<Boolean> = _unlockingNcryptsec

    private var unlockJob: Job? = null

    /** True when the last login found its account already here with a key, and switched to it. */
    var switchedToExistingAccount: Boolean = false
        private set

    val accountsFlow: StateFlow<List<AccountInfo>> = keyRepo.accountsFlow

    var isAddingAccount: Boolean = false
    var previousAccountPubkey: String? = null

    val isLoggedIn: Boolean get() = keyRepo.isLoggedIn()

    fun updateNsecInput(value: String) {
        _nsecInput.value = value
        _error.value = null
    }

    fun signUp(): Boolean {
        return try {
            val keypair = Keys.generate()
            keyRepo.saveGeneratedKeypair(keypair)
            keyRepo.reloadPrefs(keypair.pubkey.toHex())
            _npub.value = Nip19.npubEncode(keypair.pubkey)
            _signingMode.value = SigningMode.LOCAL
            _error.value = null
            // Brand-new accounts default to Fiat Mode (USD). Existing-account
            // logins do not touch these prefs, so a returning user's choice is
            // preserved and unknown-preference logins stay in Bitcoin mode.
            val fiatPrefs = FiatPreferences.get(getApplication())
            fiatPrefs.setFiatMode(true)
            fiatPrefs.setCurrency("USD")
            true
        } catch (e: Exception) {
            _error.value = "Failed to generate keys: ${e.message}"
            false
        }
    }

    fun logIn(): Boolean {
        val input = normalizeKeyInput(_nsecInput.value)
        switchedToExistingAccount = false
        if (input.isBlank()) {
            _error.value = "Please enter your key"
            return false
        }
        return when {
            input.startsWith("nsec1") -> loginWithNsec(input)
            Nip49.isNcryptsec(input) -> {
                // Not a key until it's decrypted, so hand it to the password prompt.
                _error.value = null
                _pendingNcryptsec.value = input
                false
            }
            input.startsWith("npub1") -> loginWithPublicKey("npub") { Nip19.npubDecode(input).toHex() }
            input.startsWith("nprofile1") -> loginWithPublicKey("nprofile") { Nip19.nprofileDecode(input).pubkey }
            input.length == 64 && input.all { it in '0'..'9' || it in 'a'..'f' } -> loginWithPublicKey("pubkey") { input }
            else -> {
                _error.value = "Invalid key format — enter an nsec, ncryptsec, or npub"
                false
            }
        }
    }

    private fun loginWithNsec(nsec: String): Boolean {
        return try {
            loginWithPrivkey(Nip19.nsecDecode(nsec))
            true
        } catch (e: Exception) {
            _error.value = "Invalid nsec key: ${e.message}"
            false
        }
    }

    /** Makes [privkey] the active account, then wipes it. KeyRepository stores its own copy. */
    private fun loginWithPrivkey(privkey: ByteArray) {
        try {
            val keypair = Keys.fromPrivkey(privkey)
            keyRepo.saveKeypair(keypair)
            keyRepo.reloadPrefs(keypair.pubkey.toHex())
            _npub.value = Nip19.npubEncode(keypair.pubkey)
            _signingMode.value = SigningMode.LOCAL
            _nsecInput.value = ""
            _error.value = null
        } finally {
            privkey.wipe()
        }
    }

    /**
     * Decrypts the pending `ncryptsec` and logs in with it. scrypt needs 64 MiB and a moment at
     * the usual settings, so it runs off the main thread. [onUnlocked] only fires on success;
     * failures land in [error].
     */
    fun unlockPendingNcryptsec(password: String, onUnlocked: () -> Unit) {
        val ncryptsec = _pendingNcryptsec.value ?: return
        if (_unlockingNcryptsec.value) return
        _unlockingNcryptsec.value = true
        _error.value = null
        switchedToExistingAccount = false
        unlockJob = viewModelScope.launch {
            // Held out here because withContext discards its result when canceled, and the key
            // has to be wiped then too.
            var privkey: ByteArray? = null
            try {
                withContext(Dispatchers.Default) { privkey = Nip49.decrypt(ncryptsec, password) }
                loginWithPrivkey(checkNotNull(privkey))
                _pendingNcryptsec.value = null
                onUnlocked()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Nip49.Nip49Error.WrongPassword) {
                _error.value = "Wrong password. Check it and try again."
            } catch (_: Nip49.Nip49Error.TooExpensive) {
                _error.value = "This key needs more memory than this device has"
            } catch (_: Nip49.Nip49Error.Malformed) {
                _error.value = "This isn't a valid ncryptsec key"
            } catch (e: Exception) {
                _error.value = "Couldn't use this key: ${e.message}"
            } finally {
                privkey?.wipe()
                _unlockingNcryptsec.value = false
            }
        }
    }

    /** Closes the password prompt, abandoning any unlock still running. */
    fun cancelPendingNcryptsec() {
        unlockJob?.cancel()
        _pendingNcryptsec.value = null
        _error.value = null
    }

    private fun loginWithPublicKey(kind: String, decode: () -> String): Boolean {
        return try {
            val pubkeyHex = decode()
            // Saving a read-only account replaces the stored one, private key included. If this
            // account can already sign, switch to it instead.
            val existing = keyRepo.getAccountList().find { it.pubkeyHex == pubkeyHex }
            if (existing != null && existing.signingMode != SigningMode.READ_ONLY) {
                switchAccount(pubkeyHex)
                switchedToExistingAccount = true
            } else {
                keyRepo.savePubkeyReadOnly(pubkeyHex)
                keyRepo.reloadPrefs(pubkeyHex)
                _npub.value = Nip19.npubEncode(pubkeyHex.hexToByteArray())
                _signingMode.value = SigningMode.READ_ONLY
            }
            _nsecInput.value = ""
            _error.value = null
            true
        } catch (e: Exception) {
            _error.value = "Invalid $kind: ${e.message}"
            false
        }
    }

    fun loginWithSigner(pubkeyHex: String, signerPackage: String?) {
        // Saving a signer account deletes any private key stored for it, which may be the only
        // copy. Switch to the account as it is; logging out first is how to move it to a signer.
        switchedToExistingAccount = keyRepo.hasPrivateKeyFor(pubkeyHex)
        if (switchedToExistingAccount) {
            switchAccount(pubkeyHex)
            _error.value = null
            return
        }
        keyRepo.savePubkeyOnly(pubkeyHex, signerPackage)
        keyRepo.reloadPrefs(pubkeyHex)
        _npub.value = Nip19.npubEncode(pubkeyHex.hexToByteArray())
        _signingMode.value = SigningMode.REMOTE
        _error.value = null
    }

    fun switchAccount(pubkeyHex: String) {
        keyRepo.switchToAccount(pubkeyHex)
        keyRepo.reloadPrefs(pubkeyHex)
        _npub.value = Nip19.npubEncode(pubkeyHex.hexToByteArray())
        _signingMode.value = keyRepo.getSigningMode()
    }

    /** Reorder the account list in the switcher — offset -1 moves it up, +1 moves it down. */
    fun moveAccount(pubkeyHex: String, offset: Int) {
        keyRepo.moveAccount(pubkeyHex, offset)
    }

    /**
     * Logs out the current account. Returns true if other accounts remain
     * (caller should switch to the next one), false if no accounts left
     * (caller should navigate to AUTH).
     */
    fun logOut(): Boolean {
        val next = keyRepo.removeActiveAccount()
        _npub.value = null
        _signingMode.value = null

        // If other accounts remain, switch to the first one
        if (next != null) {
            switchAccount(next.pubkeyHex)
            return true
        }
        return false
    }

    /** Back out of an unfinished sign-up. See [KeyRepository.leaveSignUp] for what is removed. */
    fun leaveSignUp(): SignUpExit {
        val exit = keyRepo.leaveSignUp()
        val active = keyRepo.getPubkeyHex()
        keyRepo.reloadPrefs(active)
        _npub.value = keyRepo.getNpub()
        _signingMode.value = if (active != null) keyRepo.getSigningMode() else null
        return exit
    }
}
