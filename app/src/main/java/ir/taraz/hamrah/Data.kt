package ir.taraz.hamrah

import androidx.room.*
import kotlinx.coroutines.flow.Flow
import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.security.MessageDigest
import java.util.UUID

internal fun operationId() = UUID.randomUUID().toString().replace("-", "")
internal fun obj(vararg values: Pair<String, Any?>) = JSONObject().apply {
    values.forEach { (key, value) -> if (value != null) put(key, value) }
}
internal fun JSONObject.string(key: String) = if (isNull(key)) "" else optString(key)
internal fun JSONArray?.objects(): List<JSONObject> = if (this == null) emptyList() else
    List(length()) { getJSONObject(it) }
internal fun String.ascii() = map {
    when (it) {
        in '۰'..'۹' -> '0' + (it - '۰')
        in '٠'..'٩' -> '0' + (it - '٠')
        '٫' -> '.'
        else -> it
    }
}.joinToString("")
internal fun String.searchKey() = ascii().replace('ي', 'ی').replace('ك', 'ک')
    .filterNot { it.isWhitespace() || it == '\u200c' }.lowercase()
internal fun String.fa() = map { if (it in '0'..'9') '۰' + (it - '0') else it }.joinToString("")
internal fun String.decimal(): BigDecimal? =
    ascii().trim().replace("٬", "").replace(",", "").takeIf { it.matches(Regex("[0-9]{1,14}(\\.[0-9]{1,6})?")) }
        ?.toBigDecimalOrNull()
internal fun scopeKey(vararg parts: String) = MessageDigest.getInstance("SHA-256")
    .digest(JSONArray(parts.toList()).toString().toByteArray()).joinToString("") { "%02x".format(it) }

@Entity
data class Workspace(
    @PrimaryKey val scope: String, val origin: String, val user: String, val store: String,
    val name: String, val currency: String, val permissions: String, val periods: String,
    val snapshotVersion: String, val downloaded: Long, val lastSync: Long = 0,
    val referenceNotice: String = ""
) {
    fun permits(permission: String) = JSONObject(permissions).optBoolean(permission)
}

@Entity(primaryKeys = ["scope", "kind", "id"])
data class Reference(val scope: String, val kind: String, val id: String, val name: String, val json: String) {
    fun data() = JSONObject(json)
    fun matches(query: String) = listOf(name, data().string("code"), data().string("barcode"),
        data().string("detail")).any { it.searchKey().contains(query.searchKey()) }
}

@Entity(primaryKeys = ["scope", "id"], indices = [Index("scope", "kind")])
data class Document(
    val scope: String, val id: String, val kind: String, val form: String, val changed: Long,
    val remoteId: String? = null, val number: String? = null, val version: Int? = null
)

@Entity(primaryKeys = ["scope", "id"], indices = [Index("scope", "state"), Index("scope", "localId")])
data class Outbox(
    val scope: String, val id: String, val localId: String, val kind: String, val template: String,
    val method: String, val path: String, val created: Long, val dependsOn: String? = null,
    val wire: String? = null, val state: String = "QUEUED", val attempts: Int = 0,
    val nextAttempt: Long = 0, val lease: Long = 0, val reason: String = "",
    val problem: String = "", val detail: String = "", val supersedes: String? = null
)

@Dao
interface TarazDao {
    @Query("SELECT * FROM Workspace ORDER BY downloaded DESC") fun workspaces(): Flow<List<Workspace>>
    @Query("SELECT * FROM Reference WHERE scope = :scope AND kind = :kind") suspend fun cachedReferences(scope: String, kind: String): List<Reference>
    @Query("DELETE FROM Reference WHERE scope = :scope AND kind = :kind") suspend fun clearReferenceKind(scope: String, kind: String)
    @Query("SELECT * FROM Workspace WHERE scope = :scope") suspend fun workspace(scope: String): Workspace?
    @Query("SELECT * FROM Workspace WHERE scope = :scope") fun watchWorkspace(scope: String): Flow<Workspace?>
    @Upsert suspend fun workspace(row: Workspace)
    @Query("UPDATE Workspace SET lastSync = :now WHERE scope = :scope") suspend fun synced(scope: String, now: Long)
    @Query("SELECT * FROM Reference WHERE scope = :scope ORDER BY name") fun references(scope: String): Flow<List<Reference>>
    @Query("DELETE FROM Reference WHERE scope = :scope") suspend fun clearReferences(scope: String)
    @Query("DELETE FROM Reference WHERE scope = :scope AND kind = 'products'")
    suspend fun clearProductReferences(scope: String)
    @Query("SELECT * FROM Reference WHERE scope = :scope AND kind = 'person_balance'")
    fun personBalances(scope: String): Flow<List<Reference>>
    @Query("DELETE FROM Reference WHERE scope = :scope AND kind = 'person_balance'")
    suspend fun clearPersonBalances(scope: String)
    @Upsert suspend fun references(rows: List<Reference>)
    @Query("SELECT * FROM Document WHERE scope = :scope AND id = :id") suspend fun document(scope: String, id: String): Document?
    @Query("SELECT * FROM Document WHERE scope = :scope ORDER BY changed DESC") fun documents(scope: String): Flow<List<Document>>
    @Upsert suspend fun document(row: Document)
    @Query("UPDATE Document SET form = :form, changed = :changed WHERE scope = :scope AND id = :id")
    suspend fun saveForm(scope: String, id: String, form: String, changed: Long)
    @Query("SELECT * FROM Outbox WHERE scope = :scope ORDER BY created DESC") fun outbox(scope: String): Flow<List<Outbox>>
    @Query("SELECT * FROM Outbox WHERE scope = :scope AND id = :id") suspend fun operation(scope: String, id: String): Outbox?
    @Query("SELECT * FROM Outbox WHERE scope = :scope AND localId = :id ORDER BY created DESC LIMIT 1")
    suspend fun latest(scope: String, id: String): Outbox?
    @Query("""SELECT q.* FROM Outbox q WHERE q.scope = :scope AND
        ((q.state = 'QUEUED' AND q.nextAttempt <= :now) OR (q.state = 'SENDING' AND q.lease <= :now)) AND
        (q.dependsOn IS NULL OR EXISTS (SELECT 1 FROM Document d WHERE d.scope = q.scope AND d.id = q.dependsOn AND d.remoteId IS NOT NULL))
        ORDER BY q.created LIMIT 1""")
    suspend fun ready(scope: String, now: Long): Outbox?
    @Query("""SELECT MIN(CASE WHEN q.state = 'SENDING' THEN q.lease ELSE q.nextAttempt END) FROM Outbox q WHERE q.scope = :scope AND q.state IN ('QUEUED','SENDING') AND
        (q.dependsOn IS NULL OR EXISTS (SELECT 1 FROM Document d WHERE d.scope = q.scope AND d.id = q.dependsOn AND d.remoteId IS NOT NULL))""")
    suspend fun nextSend(scope: String): Long?
    @Query("SELECT * FROM Outbox WHERE scope = :scope AND state = 'REVIEW' AND problem = :problem")
    suspend fun review(scope: String, problem: String): List<Outbox>
    @Upsert suspend fun outbox(row: Outbox)
}

@Database(entities = [Workspace::class, Reference::class, Document::class, Outbox::class], version = 1)
abstract class TarazDb : RoomDatabase() {
    abstract fun dao(): TarazDao
}

