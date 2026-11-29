package dev.dineos.app.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import androidx.exifinterface.media.ExifInterface
import androidx.hilt.work.HiltWorker
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import dev.dineos.api.InventoryApi
import dev.dineos.api.ReceiptsApi
import dev.dineos.api.model.IngredientOut
import dev.dineos.api.model.ReceiptCreate
import dev.dineos.api.model.ReceiptDetail
import dev.dineos.api.model.ReceiptOut
import dev.dineos.api.model.UploadUrlIn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerialName
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import retrofit2.Response
import retrofit2.http.Body
import retrofit2.http.Header
import retrofit2.http.POST
import retrofit2.http.Path
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Named
import javax.inject.Singleton
import kotlin.math.max
import kotlin.math.min

/** A photo taken on this phone that the server hasn't registered as a receipt yet. The file is
 * `<id>.jpg` in the app's private storage and is deleted only once the receipt exists, so a
 * photo taken in a walk-in freezer with no signal is never lost.
 *
 * `id` is a UUIDv7 made here and becomes the receipt's id: `POST /v1/receipts` with an id it
 * already has returns that receipt instead of making a second one, so a retried create (the
 * reply lost on a flaky network) is harmless. */
@Entity(tableName = "pending_uploads")
data class PendingUpload(
    @PrimaryKey val id: String,
    // Set once the photo is in storage: a retry then only repeats the create, not the upload.
    val objectKey: String? = null,
)

@Dao
interface UploadDao {
    @Query("SELECT * FROM pending_uploads ORDER BY id")
    fun all(): Flow<List<PendingUpload>>

    @Query("SELECT * FROM pending_uploads ORDER BY id")
    suspend fun list(): List<PendingUpload>

    @Insert
    suspend fun insert(upload: PendingUpload)

    @Query("UPDATE pending_uploads SET objectKey = :key WHERE id = :id")
    suspend fun stored(id: String, key: String?)

    @Query("DELETE FROM pending_uploads WHERE id = :id")
    suspend fun delete(id: String)
}

/** Version 3 adds the upload queue. By hand, like [AddOrders], so unsent check-offs survive. */
val AddUploads = object : Migration(2, 3) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS `pending_uploads` (`id` TEXT NOT NULL, `objectKey` TEXT, PRIMARY KEY(`id`))")
    }
}

/** The confirm body, written by hand: the generated `ConfirmLine` types `quantity` as an empty
 * class (the spec says "number or string"), which can't carry a value. Decimals travel as
 * strings, which the API parses exactly; a Double would round "0.1". */
@Serializable
data class ConfirmBody(
    @SerialName("supplier_name") val supplierName: String?,
    @SerialName("receipt_date") val receiptDate: String?, // "2026-11-29"
    @SerialName("total_cents") val totalCents: Int?,
    val lines: List<ConfirmLineBody>,
)

@Serializable
data class ConfirmLineBody(
    @SerialName("line_id") val lineId: String,
    @SerialName("ingredient_id") val ingredientId: String?, // null: not an ingredient
    val description: String,
    val quantity: String,
    val unit: String,
    @SerialName("line_total_cents") val lineTotalCents: Int,
    @SerialName("base_qty") val baseQty: String?, // set exactly when ingredientId is
)

interface ConfirmApi {
    @POST("v1/receipts/{id}/confirm")
    suspend fun confirm(@Path("id") id: String, @Body body: ConfirmBody, @Header("If-Match") ifMatch: String): Response<Unit>
}

sealed interface ConfirmResult {
    data object Saved : ConfirmResult
    /** Someone else saved this receipt since it was opened (the version moved): reload. */
    data object Changed : ConfirmResult
    data object Offline : ConfirmResult
    /** The API's own words (problem+json `detail`), when it sent any. */
    data class Rejected(val detail: String?) : ConfirmResult
}

/** Receipts: photos queue here and upload in the background; everything else (the list, a
 * receipt's lines, confirming) is live from the server, because a review needs the parse the
 * server made and confirming moves prices and stock, which only the server can do. */
@Singleton
class ReceiptsRepository @Inject constructor(
    private val api: ReceiptsApi,
    private val inventory: InventoryApi,
    private val confirmApi: ConfirmApi,
    private val dao: UploadDao,
    private val work: WorkManager,
    private val http: OkHttpClient, // no auth: the presigned URL is the credential
    @param:Named("receipt-photos") private val photos: File,
) {
    private val lock = Mutex()

    val pending: Flow<List<PendingUpload>> = dao.all()

    fun photo(id: String) = File(photos, "$id.jpg")

    suspend fun queued(): Int = dao.list().size

    /** Saves an upright, size-capped JPEG copy of the photo, queues it, and returns at once.
     * The source (a camera file or a gallery pick) can go away afterwards. */
    suspend fun add(open: () -> InputStream) {
        val id = uuid7().toString()
        withContext(Dispatchers.IO) {
            photos.mkdirs()
            // Written beside, then renamed: a crash mid-write never leaves a half photo queued.
            val part = File(photos, "$id.part")
            normalizePhoto(open, part)
            if (!part.renameTo(photo(id))) throw IOException("couldn't save the photo")
        }
        dao.insert(PendingUpload(id))
        requestUpload()
    }

    /** WorkManager runs the queue when there is a network, retries with backoff, and keeps it
     * across the app closing or the phone restarting. */
    fun requestUpload() {
        val request = OneTimeWorkRequestBuilder<ReceiptUploadWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, TimeUnit.SECONDS)
            .build()
        // Append, as for check-offs: a run reads the queue once, so a photo taken mid-run needs
        // a run after it. Extra runs find an empty queue and cost nothing.
        work.enqueueUniqueWork("receipt-upload", ExistingWorkPolicy.APPEND_OR_REPLACE, request)
    }

    /** Sends every queued photo. False if any is still queued; the rest are sent anyway, so one
     * stuck photo doesn't hold back the ones behind it. Safe to repeat at any step. */
    suspend fun upload(): Boolean = lock.withLock {
        var all = true
        for (upload in dao.list()) {
            all = try {
                send(upload)
                all
            } catch (_: IOException) {
                false
            } catch (_: SerializationException) {
                false
            }
        }
        all
    }

    private suspend fun send(upload: PendingUpload) {
        val file = photo(upload.id)
        if (!file.exists()) {
            dao.delete(upload.id) // the photo is gone (app storage cleared): nothing left to send
            return
        }
        val key = upload.objectKey ?: put(file).also { dao.stored(upload.id, it) }
        val reply = api.createReceipt(ReceiptCreate(objectKey = key, id = UUID.fromString(upload.id)))
        if (!reply.isSuccessful) {
            // A 4xx other than auth or rate limits means the server won't take this object key
            // (stale or not this tenant's): forget it so the next try uploads afresh, instead
            // of repeating a request that can't succeed. The photo itself stays queued.
            val code = reply.code()
            if (code in 400..499 && code != 401 && code != 408 && code != 429) dao.stored(upload.id, null)
            throw IOException("HTTP $code")
        }
        dao.delete(upload.id)
        file.delete()
    }

    /** Step 1 and 2 of the API's upload: get a presigned URL, then PUT the bytes straight to
     * storage with the same Content-Type it was signed for. The API never sees the image. */
    private suspend fun put(file: File): String {
        val reply = api.receiptUploadUrl(UploadUrlIn(UploadUrlIn.ContentType.imageSlashJpeg))
        val target = reply.body() ?: throw IOException("HTTP ${reply.code()}")
        val request = Request.Builder().url(target.uploadUrl).put(file.asRequestBody(JPEG)).build()
        withContext(Dispatchers.IO) {
            http.newCall(request).execute().use { if (!it.isSuccessful) throw IOException("storage HTTP ${it.code}") }
        }
        return target.objectKey
    }

    /** Recent receipts, newest first, or null when the server can't be reached. */
    // ponytail: the API pages oldest first, so this reads the first 200 and flips them; past 200
    // receipts the newest would be missing. Fix with a newest-first cursor on the API.
    suspend fun recent(): List<ReceiptOut>? = live { api.listReceipts(limit = 200) }?.items?.asReversed()

    suspend fun detail(id: String): ReceiptDetail? = live { api.getReceipt(UUID.fromString(id)) }

    // shortcut: the first 200 ingredients, like the web; search the API when a restaurant has more.
    suspend fun ingredients(): List<IngredientOut>? = live { inventory.listIngredients(limit = 200) }?.items

    /** Confirms under the version the owner reviewed (If-Match), so a save can't silently
     * overwrite a receipt that changed in the meantime. */
    suspend fun confirm(id: String, version: Int, body: ConfirmBody): ConfirmResult = try {
        val reply = confirmApi.confirm(id, body, "\"$version\"")
        when {
            reply.isSuccessful -> ConfirmResult.Saved
            reply.code() == 412 -> ConfirmResult.Changed
            else -> ConfirmResult.Rejected(problemDetail(reply.errorBody()?.string()))
        }
    } catch (_: IOException) {
        ConfirmResult.Offline
    }

    private suspend fun <T> live(call: suspend () -> Response<T>): T? = try {
        call().body()
    } catch (_: IOException) {
        null
    } catch (_: SerializationException) {
        null // a reply this build can't read (an older app): show it as unavailable, don't crash
    }

    /** Forgets every queued photo: sign-out, when the next person must not upload them. */
    suspend fun clear() = withContext(Dispatchers.IO) { photos.deleteRecursively() }

    companion object {
        private val JPEG = "image/jpeg".toMediaType()
    }
}

/** The `detail` of an RFC 9457 problem body, when it is a string (422s carry a list instead). */
fun problemDetail(body: String?): String? = try {
    body?.let { (Json.parseToJsonElement(it) as? JsonObject)?.get("detail")?.jsonPrimitive?.contentOrNull }
} catch (_: Exception) {
    null
}

// Long side in pixels. Enough for small print on a long receipt; the model scales larger
// images down anyway, so more would only cost upload time on a restaurant's Wi-Fi.
private const val MAX_SIDE = 2400

/** Decodes any photo (camera JPEG, gallery HEIC or PNG) and writes it as an upright JPEG no
 * larger than [MAX_SIDE]. Upright matters: cameras store rotation as an EXIF tag, and a model
 * reading a sideways receipt does worse. [open] is called more than once. */
fun normalizePhoto(open: () -> InputStream, out: File) {
    val rotation = open().use { ExifInterface(it).rotationDegrees }
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    open().use { BitmapFactory.decodeStream(it, null, bounds) }
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw IOException("not an image")
    // Decode at a power-of-two reduction first, so a 50 MP photo never sits in memory whole.
    var sample = 1
    while (max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= MAX_SIDE) sample *= 2
    val decoded = open().use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample }) }
        ?: throw IOException("not an image")
    val scale = min(1f, MAX_SIDE.toFloat() / max(decoded.width, decoded.height))
    val matrix = Matrix().apply {
        postScale(scale, scale)
        postRotate(rotation.toFloat())
    }
    val upright = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
    out.outputStream().use { upright.compress(Bitmap.CompressFormat.JPEG, 88, it) }
}

@HiltWorker
class ReceiptUploadWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val repository: ReceiptsRepository,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = if (repository.upload()) Result.success() else Result.retry()
}
