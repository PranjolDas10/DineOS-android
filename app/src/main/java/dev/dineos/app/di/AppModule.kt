package dev.dineos.app.di

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.preferencesDataStoreFile
import androidx.room.Room
import androidx.work.WorkManager
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dev.dineos.api.AlertsApi
import dev.dineos.api.AuthApi
import dev.dineos.api.DevicesApi
import dev.dineos.api.ChecklistsApi
import dev.dineos.api.CustomersApi
import dev.dineos.api.InventoryApi
import dev.dineos.api.MenuApi
import dev.dineos.api.OrdersApi
import dev.dineos.api.ReceiptsApi
import dev.dineos.api.RestaurantApi
import dev.dineos.api.SchedulingApi
import dev.dineos.app.data.AddUploads
import dev.dineos.app.data.ConfirmApi
import dev.dineos.app.data.ResetApi
import dev.dineos.app.data.EmulatorDns
import dev.dineos.app.data.UploadDao
import dev.dineos.app.data.AddOrders
import dev.dineos.app.data.AddOrderItems
import dev.dineos.app.data.AddShifts
import dev.dineos.app.data.AddStock
import dev.dineos.app.data.AddStorageArea
import dev.dineos.app.data.AddEdits
import dev.dineos.app.data.AddRefused
import dev.dineos.app.data.RefusedDao
import dev.dineos.app.data.EditDao
import dev.dineos.app.data.RecordApi
import dev.dineos.app.data.ShiftDao
import dev.dineos.app.data.StockDao
import dev.dineos.app.data.StockWriteApi
import dev.dineos.app.BuildConfig
import dev.dineos.app.data.AppDatabase
import dev.dineos.app.data.BearerInterceptor
import dev.dineos.app.data.ChecklistDao
import dev.dineos.app.data.KeystoreVault
import dev.dineos.app.data.OrderDao
import dev.dineos.app.data.OrderStream
import dev.dineos.app.data.SseOrderStream
import dev.dineos.app.data.FirebasePushTokens
import dev.dineos.app.data.PushTokens
import dev.dineos.app.data.Session
import dev.dineos.app.data.TokenRefresher
import kotlinx.serialization.KSerializer
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.modules.SerializersModule
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import java.io.File
import java.time.Clock
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.inject.Named
import javax.inject.Singleton

/** The generated models mark UUID fields @Contextual: this is the serializer they look up. */
object UuidSerializer : KSerializer<UUID> {
    override val descriptor = PrimitiveSerialDescriptor("UUID", PrimitiveKind.STRING)
    override fun serialize(encoder: Encoder, value: UUID) = encoder.encodeString(value.toString())
    override fun deserialize(decoder: Decoder): UUID = UUID.fromString(decoder.decodeString())
}

/** Unknown keys are ignored so the API can add a field without breaking installed apps. */
val ApiJson = Json {
    ignoreUnknownKeys = true
    serializersModule = SerializersModule { contextual(UUID::class, UuidSerializer) }
}

@Module
@InstallIn(SingletonComponent::class)
object AppModule {
    @Provides
    @Singleton
    fun session(@ApplicationContext context: Context) =
        Session(KeystoreVault(PreferenceDataStoreFactory.create { context.preferencesDataStoreFile("session") }))

    /** The phone's small settings and the cached account (see AppPrefs). */
    @Provides
    @Singleton
    fun appDataStore(@ApplicationContext context: Context): DataStore<Preferences> =
        PreferenceDataStoreFactory.create { context.preferencesDataStoreFile("app") }

    @Provides
    @Singleton
    fun http(): OkHttpClient =
        OkHttpClient.Builder().dns(EmulatorDns(BuildConfig.API_URL.toHttpUrl().host)).build()

    /** One refresher for every authenticated client: it serializes token refreshes, and the server
     * treats a refresh token used twice as theft, so two refreshers racing would end the session. */
    @Provides
    @Singleton
    fun tokenRefresher(session: Session, bare: OkHttpClient) = TokenRefresher(session, bare, BuildConfig.API_URL.toHttpUrl(), ApiJson)

    @Provides
    @Singleton
    fun retrofit(session: Session, bare: OkHttpClient, refresher: TokenRefresher): Retrofit {
        val baseUrl = BuildConfig.API_URL.toHttpUrl()
        // Sharing the bare client's connection pool: one pool, two configurations.
        val client = bare.newBuilder()
            .addInterceptor(BearerInterceptor(session))
            .authenticator(refresher)
            .build()
        return Retrofit.Builder()
            .baseUrl(baseUrl)
            .client(client)
            .addConverterFactory(ApiJson.asConverterFactory("application/json".toMediaType()))
            .build()
    }

    /** The live order feed's connection: signed in like the rest, but with a read timeout past the
     * server's 15 s heartbeat instead of the default 10 s, which would cut every quiet stream. A
     * stream silent for 45 s is dead, and that timeout is how the app finds out. */
    @Provides
    @Singleton
    fun orderStream(session: Session, bare: OkHttpClient, refresher: TokenRefresher): OrderStream {
        val client = bare.newBuilder()
            .addInterceptor(BearerInterceptor(session))
            .authenticator(refresher)
            .readTimeout(45, TimeUnit.SECONDS)
            .build()
        return SseOrderStream(client, BuildConfig.API_URL.toHttpUrl())
    }

    @Provides
    @Singleton
    fun authApi(retrofit: Retrofit): AuthApi = retrofit.create(AuthApi::class.java)

    @Provides
    @Singleton
    fun checklistsApi(retrofit: Retrofit): ChecklistsApi = retrofit.create(ChecklistsApi::class.java)

    @Provides
    @Singleton
    fun ordersApi(retrofit: Retrofit): OrdersApi = retrofit.create(OrdersApi::class.java)

    @Provides
    @Singleton
    fun receiptsApi(retrofit: Retrofit): ReceiptsApi = retrofit.create(ReceiptsApi::class.java)

    @Provides
    @Singleton
    fun inventoryApi(retrofit: Retrofit): InventoryApi = retrofit.create(InventoryApi::class.java)

    @Provides
    @Singleton
    fun customersApi(retrofit: Retrofit): CustomersApi = retrofit.create(CustomersApi::class.java)

    @Provides
    @Singleton
    fun schedulingApi(retrofit: Retrofit): SchedulingApi = retrofit.create(SchedulingApi::class.java)

    @Provides
    @Singleton
    fun devicesApi(retrofit: Retrofit): DevicesApi = retrofit.create(DevicesApi::class.java)

    @Provides
    @Singleton
    fun alertsApi(retrofit: Retrofit): AlertsApi = retrofit.create(AlertsApi::class.java)

    @Provides
    @Singleton
    fun menuApi(retrofit: Retrofit): MenuApi = retrofit.create(MenuApi::class.java)

    @Provides
    @Singleton
    fun restaurantApi(retrofit: Retrofit): RestaurantApi = retrofit.create(RestaurantApi::class.java)

    @Provides
    @Singleton
    fun pushTokens(tokens: FirebasePushTokens): PushTokens = tokens

    @Provides
    @Singleton
    fun confirmApi(retrofit: Retrofit): ConfirmApi = retrofit.create(ConfirmApi::class.java)

    @Provides
    @Singleton
    fun resetApi(retrofit: Retrofit): ResetApi = retrofit.create(ResetApi::class.java)

    @Provides
    @Singleton
    fun stockWriteApi(retrofit: Retrofit): StockWriteApi = retrofit.create(StockWriteApi::class.java)

    @Provides
    @Singleton
    fun recordApi(retrofit: Retrofit): RecordApi = retrofit.create(RecordApi::class.java)

    /** Queued waste and check-off photos, named by the op they belong to. App-private, like the
     * receipt photos. */
    @Provides
    @Named("photos")
    fun photos(@ApplicationContext context: Context): File = File(context.filesDir, "photos")

    /** Queued receipt photos: app-private, so no storage permission and no other app sees them. */
    @Provides
    @Named("receipt-photos")
    fun receiptPhotos(@ApplicationContext context: Context): File = File(context.filesDir, "receipts")

    @Provides
    @Singleton
    fun database(@ApplicationContext context: Context): AppDatabase =
        Room.databaseBuilder(context, AppDatabase::class.java, "dineos.db").addMigrations(AddOrders, AddUploads, AddStock, AddShifts, AddEdits, AddRefused, AddOrderItems, AddStorageArea).build()

    @Provides
    fun checklistDao(db: AppDatabase): ChecklistDao = db.checklist()

    @Provides
    fun orderDao(db: AppDatabase): OrderDao = db.orders()

    @Provides
    fun uploadDao(db: AppDatabase): UploadDao = db.uploads()

    @Provides
    fun stockDao(db: AppDatabase): StockDao = db.stock()

    @Provides
    fun shiftDao(db: AppDatabase): ShiftDao = db.shifts()

    @Provides
    fun editDao(db: AppDatabase): EditDao = db.edits()

    @Provides
    fun refusedDao(db: AppDatabase): RefusedDao = db.refused()

    /** "Today" and its midnight come from the phone's clock and zone; the phone is at the
     * restaurant. A test passes a fixed clock instead. */
    @Provides
    fun clock(): Clock = Clock.systemDefaultZone()

    @Provides
    fun workManager(@ApplicationContext context: Context): WorkManager = WorkManager.getInstance(context)
}
