package dev.dineos.app.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class Tokens(val access: String, val refresh: String)

/** Where the token pair lives between launches. An interface because the real one needs the
 * Android Keystore, which a JVM unit test doesn't have. */
interface TokenVault {
    suspend fun read(): Tokens?
    suspend fun write(tokens: Tokens?)
}

/** Who is signed in. The tokens are held in memory so the network layer can read them without
 * touching disk on every request; the vault is only read once per process and written on change. */
class Session(private val vault: TokenVault) {
    private val _tokens = MutableStateFlow<Tokens?>(null)
    private val _loaded = MutableStateFlow(false)
    private val loading = Mutex()
    private val writing = Mutex() // makes replace()'s compare and its write one step

    /** null = signed out (or not loaded yet: check [loaded] before showing the sign-in screen). */
    val tokens: StateFlow<Tokens?> = _tokens
    val loaded: StateFlow<Boolean> = _loaded

    /** Reads the vault the first time it is called in this process; later calls return at once.
     * Every reader calls it, not only the screen: WorkManager can start the app's process with no
     * activity at all to run a sync, and that sync needs the saved tokens too. */
    suspend fun ensureLoaded() {
        if (_loaded.value) return
        loading.withLock {
            if (_loaded.value) return
            _tokens.value = vault.read()
            _loaded.value = true
        }
    }

    /** Sign-in and sign-out: replaces whatever is there. */
    suspend fun set(tokens: Tokens?) = writing.withLock { write(tokens) }

    /** A refresh's result: written only if [from] is still the current refresh token, and
     * whether it was. A refresh can finish after the owner signed out (or signed in again);
     * writing its pair then would silently sign the old session back in. */
    suspend fun replace(from: String, tokens: Tokens?): Boolean = writing.withLock {
        ensureLoaded()
        if (_tokens.value?.refresh != from) return false
        write(tokens)
        true
    }

    private suspend fun write(tokens: Tokens?) {
        ensureLoaded() // or a load still to come would overwrite these with the old pair
        vault.write(tokens)
        _tokens.value = tokens
    }
}
