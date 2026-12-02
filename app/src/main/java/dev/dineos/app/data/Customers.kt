package dev.dineos.app.data

import dev.dineos.api.CustomersApi
import dev.dineos.api.model.CustomerDetail
import dev.dineos.api.model.CustomerOut
import kotlinx.serialization.SerializationException
import java.io.IOException
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/** Who orders and how much they spend, read live (managers only: the server refuses staff).
 * Null means the server couldn't be reached or answered with an error; the screen offers a retry. */
@Singleton
class CustomersRepository @Inject constructor(private val api: CustomersApi) {
    /** The 200 most recent customers: one page, the server's order. Searching is on the dashboard. */
    suspend fun list(): List<CustomerOut>? = safely { api.listCustomers(limit = 200).body()?.items }

    suspend fun detail(id: String): CustomerDetail? = safely {
        val uuid = runCatching { UUID.fromString(id) }.getOrNull() ?: return@safely null
        api.getCustomer(uuid).body()
    }

    private suspend fun <T> safely(block: suspend () -> T?): T? = try {
        block()
    } catch (_: IOException) {
        null
    } catch (_: SerializationException) {
        null
    }
}
