package dev.dineos.app.data

import dev.dineos.api.InventoryApi
import dev.dineos.api.MenuApi
import dev.dineos.api.model.DishCost
import dev.dineos.api.model.MenuItemOut
import dev.dineos.api.model.SupplierOut
import dev.dineos.api.model.WasteOut
import kotlinx.serialization.SerializationException
import java.io.IOException
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/** The More screens that only read: live from the server, nothing cached or queued. Each call
 * returns null when the server couldn't be reached, answered with an error, or sent something
 * this build can't read, and the screen then says so and offers a retry. */
@Singleton
class MoreRepository @Inject constructor(private val menu: MenuApi, private val inventory: InventoryApi) {
    suspend fun menuItems(): List<MenuItemOut>? = safely {
        val out = mutableListOf<MenuItemOut>()
        var cursor: UUID? = null
        repeat(20) {
            val page = menu.listMenuItems(cursor, 200).body() ?: return@safely null
            out += page.items
            cursor = page.nextCursor ?: return@safely out
        }
        out
    }

    suspend fun dishCost(id: String): DishCost? = safely { menu.getDishCost(UUID.fromString(id)).body() }

    suspend fun suppliers(): List<SupplierOut>? = safely {
        val out = mutableListOf<SupplierOut>()
        var cursor: UUID? = null
        repeat(20) {
            val page = inventory.listSuppliers(cursor, 200).body() ?: return@safely null
            out += page.items
            cursor = page.nextCursor ?: return@safely out
        }
        out
    }

    /** Most recent first, the server's order; one page of 100 is the log's first screen. */
    suspend fun waste(): List<WasteOut>? = safely { inventory.listWaste(null, 100).body()?.items }

    private suspend fun <T> safely(block: suspend () -> T?): T? = try {
        block()
    } catch (_: IOException) {
        null
    } catch (_: SerializationException) {
        null
    }
}
