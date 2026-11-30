package dev.dineos.app.data

/** A record's editable fields by API name, values as the API spells them after [RecordKind.read]
 * normalized them ("2000", not "2000.000"), null for "not set". Plain string equality then means
 * "the same value", which is what the merge below compares. */
typealias Fields = Map<String, String?>

/** One field both sides changed, to different values: only a person can pick. */
data class FieldConflict(val field: String, val base: String?, val mine: String?, val theirs: String?)

/** What a three-way merge settled. [patch] is what still has to be sent on top of theirs (the
 * fields only I changed); [conflicts] need a choice; [theirsOnly] are the fields only they
 * changed, kept as they are, listed so the screen can say what moved under me. */
data class Merge(val patch: Fields, val conflicts: List<FieldConflict>, val theirsOnly: Set<String>) {
    /** The patch once every conflict has a [choices] entry. Choosing their value sends nothing:
     * the server already has it. */
    fun resolved(choices: Fields): Fields {
        require(conflicts.all { it.field in choices }) { "every conflict needs a choice" }
        // Not takeIf: a chosen null ("not set") is a value to send, not "no choice".
        return patch + conflicts.filter { choices.getValue(it.field) != it.theirs }.associate { it.field to choices.getValue(it.field) }
    }
}

/** The three-way merge of a queued edit. [base] is the record as I read it (every editable
 * field), [mine] the fields I changed, [theirs] the server's record now. Per field I changed:
 * - they left it alone (theirs == base): mine goes in the patch;
 * - they made the same change (theirs == mine): nothing to send, nothing to ask;
 * - they changed it to something else: a conflict.
 * A "change" of mine equal to the base is no change, so theirs wins it without asking.
 * Fields I didn't touch always stay theirs. Pure, so every case is a unit test. */
fun merge3(base: Fields, mine: Fields, theirs: Fields): Merge {
    val patch = mutableMapOf<String, String?>()
    val conflicts = mutableListOf<FieldConflict>()
    for ((field, value) in mine) {
        val was = base[field]
        val now = theirs[field]
        when {
            value == was || value == now -> Unit
            now == was -> patch[field] = value
            else -> conflicts += FieldConflict(field, was, value, now)
        }
    }
    val theirsOnly = theirs.keys.filterTo(mutableSetOf()) { it !in mine && theirs[it] != base[it] }
    return Merge(patch, conflicts, theirsOnly)
}
