package dev.dineos.app.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.dineos.app.data.EditRepository
import dev.dineos.app.data.EditableRecord
import dev.dineos.app.data.FieldConflict
import dev.dineos.app.data.FieldType
import dev.dineos.app.data.Fields
import dev.dineos.app.data.RecordKind
import dev.dineos.app.data.Session
import dev.dineos.app.data.SupplierItem
import dev.dineos.app.data.baseFields
import dev.dineos.app.data.merge3
import dev.dineos.app.data.mineFields
import dev.dineos.app.data.theirsFields
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.math.BigDecimal
import javax.inject.Inject

/** A value as a form shows it: quantities in the unit the owner counts in ("2" kg, not "2000"
 * g), nothing for "not set". */
fun shownValue(kind: RecordKind, field: String, stored: String?, unit: String?): String = when {
    stored == null -> ""
    kind.fields[field] == FieldType.Qty -> plain(CountUnit.of(unit.orEmpty()).fromBase(BigDecimal(stored)))
    else -> stored
}

private val EmailShape = Regex("""^[^@\s]+@[^@\s]+$""")

/** What the owner typed, as the API stores it; blank is "not set". Failure when it isn't a value
 * this field can take (letters in a quantity, a blank name), so the form can't be saved. */
fun storedValue(kind: RecordKind, field: String, typed: String, unit: String?): Result<String?> {
    val text = typed.trim()
    return when (kind.fields.getValue(field)) {
        FieldType.Text -> if (text.isEmpty()) Result.failure(IllegalArgumentException(field)) else Result.success(text)
        // The API's rule for an email (SupplierUpdate): a refused edit would only come back later.
        FieldType.OptionalText -> if (field == "email" && text.isNotEmpty() && !EmailShape.matches(text)) Result.failure(IllegalArgumentException(field)) else Result.success(text.ifEmpty { null })
        FieldType.Qty -> when {
            text.isEmpty() -> Result.success(null)
            else -> parseAmount(text)?.let { Result.success(CountUnit.of(unit.orEmpty()).toBase(it).toPlainString()) }
                ?: Result.failure(IllegalArgumentException(field))
        }
    }
}

/** A person's pick for one conflicting field. */
sealed interface Choice {
    data object Mine : Choice
    data object Theirs : Choice
    data class Typed(val text: String) : Choice
}

/** One record on the merge screen: the fields both sides changed ([conflicts], each waiting on
 * a [choices] entry), and what merged without asking, said out loud: [mineOnly] goes to the
 * server, [theirsOnly] was changed there and stays. */
data class ConflictUi(
    val editId: String,
    val kind: RecordKind,
    val label: String,
    val unit: String?,
    val conflicts: List<FieldConflict>,
    val mineOnly: Fields,
    val theirsOnly: Fields,
    val choices: Map<String, Choice> = emptyMap(),
) {
    /** The value each choice stands for, once every conflict has a valid one; else null. */
    fun picked(): Fields? = conflicts.associate { c ->
        c.field to when (val choice = choices[c.field] ?: return null) {
            Choice.Mine -> c.mine
            Choice.Theirs -> c.theirs
            is Choice.Typed -> storedValue(kind, c.field, choice.text, unit).getOrElse { return null }
        }
    }
}

/** Record edits (par and reorder from Count, supplier details from More) and the merge screen
 * for the ones that met someone else's save. */
@HiltViewModel
class EditViewModel @Inject constructor(private val edits: EditRepository, session: Session) : ViewModel() {
    private val choices = MutableStateFlow<Map<String, Map<String, Choice>>>(emptyMap())

    val conflicts: StateFlow<List<ConflictUi>> = combine(edits.conflicts, choices) { list, picked ->
        list.map { edit ->
            val theirs = edit.theirsFields.orEmpty()
            val merge = merge3(edit.baseFields, edit.mineFields, theirs)
            ConflictUi(
                edit.id,
                RecordKind.valueOf(edit.kind),
                edit.label,
                edit.unit,
                merge.conflicts,
                merge.patch,
                merge.theirsOnly.associateWith { theirs[it] },
                picked[edit.id].orEmpty().filterKeys { f -> merge.conflicts.any { it.field == f } },
            )
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** The suppliers the phone has, with its unsent edits on top: the list reads offline. */
    val suppliers: StateFlow<List<SupplierItem>?> = edits.suppliers
        .map<List<SupplierItem>, List<SupplierItem>?> { it }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val _suppliersOffline = MutableStateFlow<Boolean?>(null)

    /** Null until the first refresh has answered (an empty list before that isn't "no suppliers");
     * then true after a refresh that couldn't reach the server, until one does. */
    val suppliersOffline: StateFlow<Boolean?> = _suppliersOffline

    /** The Suppliers screen opening: bring the list up to date; the phone's copy shows meanwhile. */
    fun refreshSuppliers() {
        viewModelScope.launch { _suppliersOffline.value = !edits.refreshSuppliers() }
    }

    /** False once a record couldn't be read: the phone has no copy and no connection. */
    private val _reachable = MutableStateFlow(true)
    val reachable: StateFlow<Boolean> = _reachable

    init {
        // Half-made choices belong to the person who made them, not the next one on this phone.
        viewModelScope.launch { session.tokens.collect { if (it == null) choices.value = emptyMap() } }
    }

    fun record(kind: RecordKind, id: String): Flow<EditableRecord?> = edits.record(kind, id)

    /** A form opening: read the record from the server if this phone has never had it. */
    fun open(kind: RecordKind, id: String) {
        _reachable.value = true
        viewModelScope.launch {
            if (edits.record(kind, id).first() == null) _reachable.value = edits.fetch(kind, id)
        }
    }

    /** [typed] has every form field as the owner sees it; the caller checked [storedValue]. */
    fun save(kind: RecordKind, id: String, unit: String?, typed: Map<String, String>) {
        val values = typed.mapValues { (f, t) -> storedValue(kind, f, t, unit).getOrThrow() }
        viewModelScope.launch { edits.edit(kind, id, values) }
    }

    fun choose(editId: String, field: String, choice: Choice) =
        choices.update { it + (editId to (it[editId].orEmpty() + (field to choice))) }

    /** Sends the merged record. Does nothing until every conflict has a choice. */
    fun resolve(editId: String) {
        val ui = conflicts.value.firstOrNull { it.editId == editId } ?: return
        val picked = ui.picked() ?: return
        viewModelScope.launch { if (edits.resolve(editId, picked)) choices.update { it - editId } }
    }

    fun discard(editId: String) {
        viewModelScope.launch {
            edits.discard(editId)
            choices.update { it - editId }
        }
    }
}
