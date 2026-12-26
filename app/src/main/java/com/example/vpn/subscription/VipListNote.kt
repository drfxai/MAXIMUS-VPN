package com.example.vpn.subscription

/**
 * The note a VIP refresh shows when a signed, verified list carries configs this app cannot read. The readable
 * ones are applied; the unreadable ones are skipped and counted here with their reasons. Reasons never carry
 * the link, and a UUID, key or password a reason quotes is masked.
 */
object VipListNote {

    private val UUID_LIKE = Regex("[0-9a-fA-F]{8}-?[0-9a-fA-F]{4}-?[0-9a-fA-F]{4}-?[0-9a-fA-F]{4}-?[0-9a-fA-F]{12}")
    private val LONG_TOKEN = Regex("[A-Za-z0-9_+/=-]{20,}")
    private val LONG_QUOTED = Regex("'([^']{13,})'")

    /** One masked, de-duplicated, short line per distinct reason. */
    fun reasons(raw: List<String>): List<String> = raw.asSequence()
        .map { mask(it).trim().removeSuffix(".").take(140) }
        .filter { it.isNotBlank() }
        .distinct()
        .take(3)
        .toList()

    fun mask(reason: String): String = reason
        .replace(LONG_QUOTED, "'…'")
        .replace(UUID_LIKE, "…")
        .replace(LONG_TOKEN, "…")

    /** "VIP list updated; 4 config(s) skipped because this app could not read them (reason)." */
    fun skipped(count: Int, raw: List<String>): String {
        val why = reasons(raw).joinToString("; ")
        return "VIP list updated; $count config(s) skipped because this app could not read them" +
            (if (why.isNotEmpty()) " ($why)" else "") + "."
    }

    /** Every signed config was unreadable: nothing is applied and the servers on the phone stay. */
    fun noneReadable(count: Int, raw: List<String>): String {
        val why = reasons(raw).joinToString("; ")
        return "VIP list had $count config(s) and this app could read none of them" +
            (if (why.isNotEmpty()) " ($why)" else "") + "; the previous list stays in use"
    }
}
