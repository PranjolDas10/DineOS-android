package dev.dineos.app

import dev.dineos.api.AuthApi
import dev.dineos.api.model.Me
import dev.dineos.app.data.Account
import dev.dineos.app.data.AccountRepository
import dev.dineos.app.data.AppPrefs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Response
import java.io.IOException
import java.util.UUID

/** /auth/me is asked for from start-up, More and every day's shifts; these pin that one reply
 * serves them, and that nothing from another restaurant or session is ever served. */
class AccountMemoTest {
    private val tenant = UUID.randomUUID()
    private val auth = mockk<AuthApi>()
    private val saved = MutableStateFlow<Account?>(null)
    private val prefs = mockk<AppPrefs>(relaxed = true) { every { account } returns saved }
    private val repository = AccountRepository(auth, prefs)

    private fun me(id: UUID = tenant) = Me(restaurant = "Spice Route", timezone = "UTC", currency = "USD", today = "2026-11-29", email = null, userId = UUID.randomUUID(), tenantId = id, role = Me.Role.owner, memberships = emptyList())

    private fun savedAs(id: UUID) {
        saved.value = Account(id.toString(), "Spice Route", "owner", "UTC")
    }

    @Test
    fun `a second ask inside the window is served from the first reply`() = runTest {
        coEvery { auth.me() } returns Response.success(me())
        savedAs(tenant)

        repository.me()
        repository.me()
        repository.me()

        coVerify(exactly = 1) { auth.me() }
    }

    @Test
    fun `callers that arrive together share one request`() = runTest {
        coEvery { auth.me() } coAnswers { delay(50); Response.success(me()) }
        savedAs(tenant)

        val replies = List(4) { async { repository.me() } }.awaitAll()

        assertEquals(4, replies.count { it?.tenantId == tenant })
        coVerify(exactly = 1) { auth.me() }
    }

    @Test
    fun `an old reply is asked for again, and a zero window always asks`() = runTest {
        coEvery { auth.me() } returns Response.success(me())
        savedAs(tenant)

        repository.me()
        repository.me(maxAgeMillis = 0)

        coVerify(exactly = 2) { auth.me() }
    }

    @Test
    fun `after a switch or sign-out wipes the saved account, the old reply is never served`() = runTest {
        coEvery { auth.me() } returns Response.success(me())
        savedAs(tenant)
        repository.me()

        saved.value = null // the wipe
        repository.me()
        savedAs(UUID.randomUUID()) // another restaurant saved since
        repository.me()

        coVerify(exactly = 3) { auth.me() }
    }

    @Test
    fun `invalidate forgets the reply even when the saved account is unchanged`() = runTest {
        coEvery { auth.me() } returns Response.success(me())
        savedAs(tenant)
        repository.me()

        repository.invalidate()
        repository.me()

        coVerify(exactly = 2) { auth.me() }
    }

    @Test
    fun `a failed ask is null and is not remembered`() = runTest {
        savedAs(tenant)
        coEvery { auth.me() } throws IOException("no signal")
        assertNull(repository.me())

        coEvery { auth.me() } returns Response.error(500, "".toResponseBody())
        assertNull(repository.me())

        coEvery { auth.me() } returns Response.success(me())
        assertEquals(tenant, repository.me()?.tenantId)
    }

    @Test
    fun `refresh saves the account, and two refreshes at start-up make one request`() = runTest {
        coEvery { auth.me() } returns Response.success(me())

        assertTrue(repository.refresh())
        savedAs(tenant) // what the first one stored
        assertTrue(repository.refresh())

        coVerify(exactly = 1) { auth.me() }
        coVerify(exactly = 2) { prefs.saveAccount(any()) }
    }

    @Test
    fun `refresh is false when the server cannot be reached`() = runTest {
        coEvery { auth.me() } throws IOException("no signal")

        assertFalse(repository.refresh())
    }
}
