package com.example.panels.servers.panel

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** Bulk users for resellers: names, operation UUIDs and request bodies as HiddifyPanel v14.2.0 expects them. */
object HiddifyBulk {
    /** Users created in one go from the phone (Hiddify itself accepts up to 10 000). */
    const val MAX_CREATE = 500
    /** Users one bulk action may touch from the phone. */
    const val MAX_SELECTED = 5000
    /** Users per `users/bulk/` request, so progress moves and one request stays small. */
    const val CHUNK = 200
    /** Hiddify's bounds for adding days in bulk. */
    const val MAX_ADD_DAYS = 3650
    /** Room left in Hiddify's 512-character name for the `-NNN` suffix. */
    const val MAX_PREFIX = 60

    /** `prefix-01` … `prefix-N` with Hiddify's zero padding (width of N); the bare prefix when [count] is 1. */
    fun names(prefix: String, count: Int): List<String> {
        val p = prefix.trim()
        require(p.isNotEmpty() && p.length <= MAX_PREFIX && p.none { it.isISOControl() }) { "Enter a name prefix (up to $MAX_PREFIX characters)" }
        require(count in 1..MAX_CREATE) { "Count must be between 1 and $MAX_CREATE" }
        if (count == 1) return listOf(p)
        val width = count.toString().length
        return (1..count).map { "$p-" + it.toString().padStart(width, '0') }
    }

    /**
     * The user UUIDs of operation [op]: the same op always gives the same UUIDs, so a repeat after a
     * lost answer finds the users already made instead of adding more.
     */
    fun operationUuids(op: String, count: Int): List<String> =
        (1..count).map { UUID.nameUUIDFromBytes("maximus-hiddify-bulk:$op:$it".toByteArray()).toString() }

    fun takenNames(users: List<HiddifyAdminApi.User>, names: List<String>): Int {
        val wanted = names.toHashSet()
        return users.count { it.name in wanted }
    }

    fun validateAmounts(action: HiddifyAdminApi.BulkAction, days: Int, gb: Double) {
        when (action) {
            HiddifyAdminApi.BulkAction.ADD_DAYS -> require(days in 1..MAX_ADD_DAYS) { "Days must be between 1 and $MAX_ADD_DAYS" }
            HiddifyAdminApi.BulkAction.ADD_GB -> require(gb.isFinite() && gb > 0.0 && gb <= HiddifyAdminApi.MAX_GB) { "Traffic must be between 0 and ${HiddifyAdminApi.MAX_GB} GB" }
            else -> Unit
        }
    }

    /** The body of `POST users/bulk/`. Adding GB is Hiddify's `add_limits` with no days. */
    fun actionBody(action: HiddifyAdminApi.BulkAction, uuids: List<String>, days: Int, gb: Double): JSONObject {
        val o = JSONObject().put("action", action.wire).put("uuids", JSONArray(uuids))
        when (action) {
            HiddifyAdminApi.BulkAction.ADD_DAYS -> o.put("days", days)
            HiddifyAdminApi.BulkAction.ADD_GB -> o.put("gb", gb).put("days", 0)
            else -> Unit
        }
        return o
    }

    /** The same change for one user, for panels without `users/bulk/` (capped like Hiddify caps it). */
    fun singleEdit(action: HiddifyAdminApi.BulkAction, u: HiddifyAdminApi.User, days: Int, gb: Double): HiddifyAdminApi.UserEdit = when (action) {
        HiddifyAdminApi.BulkAction.ENABLE -> HiddifyAdminApi.UserEdit(enable = true)
        HiddifyAdminApi.BulkAction.DISABLE -> HiddifyAdminApi.UserEdit(enable = false)
        HiddifyAdminApi.BulkAction.ADD_DAYS -> HiddifyAdminApi.UserEdit(packageDays = minOf(HiddifyAdminApi.MAX_DAYS, u.packageDays.coerceAtLeast(0) + days))
        HiddifyAdminApi.BulkAction.ADD_GB -> HiddifyAdminApi.UserEdit(limitGb = minOf(HiddifyAdminApi.MAX_GB.toDouble(), u.limitGb.coerceAtLeast(0.0) + gb))
        HiddifyAdminApi.BulkAction.DELETE -> error("Delete has no edit")
    }
}
