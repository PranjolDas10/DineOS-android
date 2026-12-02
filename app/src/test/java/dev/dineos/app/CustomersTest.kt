package dev.dineos.app

import dev.dineos.api.CustomersApi
import dev.dineos.api.model.CustomerDetail
import dev.dineos.api.model.CustomerOut
import dev.dineos.api.model.CustomerPage
import dev.dineos.app.data.CustomersRepository
import dev.dineos.app.data.SignOutGate
import dev.dineos.app.ui.CustomersViewModel
import dev.dineos.app.ui.Load
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import retrofit2.Response
import java.io.IOException
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
class CustomersTest {
    private val api: CustomersApi = mockk()
    private val repository = CustomersRepository(api)
    private val id = UUID.randomUUID()

    @Before fun before() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After fun after() = Dispatchers.resetMain()

    private fun customer(name: String?) = CustomerOut(id, name, "4417", 3, 7050, 2350, "2026-11-01T18:00:00Z", "2026-11-28T19:30:00Z")

    private fun detail() = CustomerDetail(id, "Asha P.", null, 3, 7050, 2350, "2026-11-01T18:00:00Z", "2026-11-28T19:30:00Z", emptyList(), emptyList(), emptyList())

    @Test
    fun `the list is the server's page, and a refusal or a dropped connection is null so the screen can retry`() = runTest {
        coEvery { api.listCustomers(any(), any(), any(), any()) } returns Response.success(CustomerPage(listOf(customer("Asha P.")), null))
        assertEquals(listOf("Asha P."), repository.list()?.map { it.name })

        coEvery { api.listCustomers(any(), any(), any(), any()) } returns Response.error(403, "{}".toResponseBody())
        assertNull(repository.list())

        coEvery { api.listCustomers(any(), any(), any(), any()) } throws IOException("offline")
        assertNull(repository.list())
    }

    @Test
    fun `opening a customer loads it once, and another customer's answer never shows for this one`() = runTest {
        coEvery { api.getCustomer(id) } returns Response.success(detail())
        val vm = CustomersViewModel(repository, SignOutGate())

        vm.openCustomer(id.toString())
        val first = vm.open.value
        assertEquals(id.toString(), first?.first)
        assertTrue(first?.second is Load.Ready)

        // Same customer, already loaded: nothing to fetch again.
        vm.openCustomer(id.toString())
        assertEquals(first, vm.open.value)

        val other = UUID.randomUUID()
        coEvery { api.getCustomer(other) } throws IOException("offline")
        vm.openCustomer(other.toString())
        assertEquals(other.toString() to Load.Failed, vm.open.value)
    }
}
