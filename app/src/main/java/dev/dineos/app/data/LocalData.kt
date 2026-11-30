package dev.dineos.app.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject
import javax.inject.Named
import javax.inject.Singleton

/** Everything this phone keeps for one restaurant: the Room caches and queues, queued photos and
 * the cached account. Sign-out and a restaurant switch both end with this, so neither can
 * forget a table the other remembers. The theme is the phone's, not the restaurant's, and stays. */
@Singleton
class LocalData @Inject constructor(
    private val db: AppDatabase,
    private val receipts: ReceiptsRepository,
    private val prefs: AppPrefs,
    @param:Named("photos") private val photos: File,
) {
    suspend fun wipe() {
        withContext(Dispatchers.IO) { db.clearAllTables() }
        receipts.clear()
        withContext(Dispatchers.IO) { photos.deleteRecursively() }
        prefs.forgetTenant()
    }
}
