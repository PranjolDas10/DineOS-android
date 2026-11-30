package dev.dineos.app.data

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow
import javax.inject.Inject
import javax.inject.Singleton

/** The queues an op can be refused from. */
enum class RefusedKind { Check, CheckPhoto, Count, Waste, Edit }

/** An op the server turned down for good (see [Refusals]). It leaves its queue, so nothing is
 * retried forever, but it isn't forgotten: it stays here, with the reason, until a person
 * discards it. Dropping it silently would leave a count or a check-off the owner believes was
 * saved. Only what is needed to say what it was is kept: the op itself can't be sent again. */
@Entity(tableName = "refused_ops")
data class RefusedOp(
    @PrimaryKey val id: String, // the op's own id, so a second refusal of the same op replaces
    val kind: String, // RefusedKind name
    val subject: String, // what it was about: an ingredient, a checklist line, a supplier
    val code: Int, // the HTTP status
    val detail: String?, // the server's own words, when it gave a plain sentence
    val at: Long, // epoch millis
)

@Dao
abstract class RefusedDao {
    @Query("SELECT * FROM refused_ops ORDER BY at DESC, id")
    abstract fun all(): Flow<List<RefusedOp>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun insert(ops: List<RefusedOp>)

    @Query("DELETE FROM refused_ops WHERE id = :id")
    abstract suspend fun delete(id: String)
}

/** Version 7 adds the refused-ops list. By hand, like the others, so unsent work survives. */
val AddRefused = object : Migration(6, 7) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `refused_ops` (`id` TEXT NOT NULL, `kind` TEXT NOT NULL, `subject` TEXT NOT NULL, " +
                "`code` INTEGER NOT NULL, `detail` TEXT, `at` INTEGER NOT NULL, PRIMARY KEY(`id`))",
        )
    }
}

/** Where every queue reports what the server refused. Written before the op leaves its queue: a
 * crash in between means the op is sent and refused again, which just replaces this row. */
@Singleton
class RefusedOps @Inject constructor(private val dao: RefusedDao) {
    val all: Flow<List<RefusedOp>> = dao.all()

    suspend fun <T> record(kind: RefusedKind, refusals: List<Refusal<T>>, id: (T) -> String, subject: suspend (T) -> String) {
        if (refusals.isEmpty()) return
        val now = System.currentTimeMillis()
        dao.insert(refusals.map { RefusedOp(id(it.op), kind.name, subject(it.op), it.code, it.detail, now) })
    }

    suspend fun discard(id: String) = dao.delete(id)
}
