package dev.dineos.app.data

import java.util.concurrent.CopyOnWriteArrayList
import javax.inject.Inject
import javax.inject.Singleton

/** Sign-out wipes every cached table. A pull-to-refresh still in flight on another screen would
 * write its reply back into the freshly wiped cache, so the owner's data would be on the phone
 * for the next person. A screen's ViewModel registers a hook that stops its refresh; sign-out
 * runs them all, and waits for them, before it wipes. */
@Singleton
class SignOutGate @Inject constructor() {
    private val hooks = CopyOnWriteArrayList<suspend () -> Unit>()

    /** Returns what to call to unregister, for the ViewModel's onCleared. */
    fun beforeWipe(hook: suspend () -> Unit): () -> Unit {
        hooks += hook
        return { hooks -= hook }
    }

    suspend fun stopRefreshes() = hooks.forEach { it() }
}
