package dev.dineos.app.data

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import androidx.exifinterface.media.ExifInterface
import dev.dineos.api.model.UploadUrlIn
import dev.dineos.api.model.UploadUrlOut
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import retrofit2.Response
import java.io.File
import java.io.IOException
import java.io.InputStream
import kotlin.math.max
import kotlin.math.min

// Long side in pixels. Enough for small print on a long receipt; the model scales larger
// images down anyway, so more would only cost upload time on a restaurant's Wi-Fi.
private const val MAX_SIDE = 2400

private val JPEG = "image/jpeg".toMediaType()

/** What every presign endpoint takes: the app only ever sends JPEG. */
val JpegUpload = UploadUrlIn(UploadUrlIn.ContentType.imageSlashJpeg)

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

/** Keeps an upright, size-capped copy of a photo at [dest]. Written beside, then renamed: a
 * crash mid-write never leaves a half photo queued. */
suspend fun savePhoto(open: () -> InputStream, dest: File) = withContext(Dispatchers.IO) {
    dest.parentFile?.mkdirs()
    val part = File(dest.parentFile, "${dest.name}.part")
    try {
        normalizePhoto(open, part)
        if (!part.renameTo(dest)) throw IOException("couldn't save the photo")
    } finally {
        part.delete() // gone after a rename; a leftover after a failure
    }
}

/** The API's two-step upload: get a presigned URL from [presign], then PUT the bytes straight to
 * storage with the Content-Type it was signed for. The API never sees the image. Returns the
 * object key to hand back to the API. [http] carries no auth: the URL is the credential. */
suspend fun uploadPhoto(http: OkHttpClient, file: File, presign: suspend () -> Response<UploadUrlOut>): String {
    val reply = presign()
    val target = reply.body() ?: throw IOException("HTTP ${reply.code()}")
    val request = Request.Builder().url(target.uploadUrl).put(file.asRequestBody(JPEG)).build()
    withContext(Dispatchers.IO) {
        http.newCall(request).execute().use { if (!it.isSuccessful) throw IOException("storage HTTP ${it.code}") }
    }
    return target.objectKey
}
