package com.example.vpn.sidecar

import java.io.File

/**
 * Gives Shir o Khorshid the Psiphon servers this phone already knows.
 *
 * Build 175 report (filtered cellular network): Shir o Khorshid printed only NetworkID, ListeningSocksProxyPort and
 * `AvailableEgressRegions []`, then nothing for 120 s, while Psiphon over Lantern had a tunnel in about 2 s. An empty
 * region list is the core saying its data store holds no server entry: the fork keeps its own data store
 * (engines/shirokhorshid/data), empty on first use, and the remote server list it would fetch is filtered on that link.
 * With no server entry there is nothing to dial, not even a CDN-fronted one (those reuse FRONTED-MEEK server entries).
 * Psiphon's own data store (filled by direct Psiphon or by Psiphon over Lantern, which fetches the list through
 * Lantern) has them.
 *
 * Both programs are the same tunnel core (the fork is upstream 4d6eb0e8 plus its additions, the commit our Psiphon is
 * built from), built without data-store tags, so both use the same bolt file `psiphon.boltdb` with the same buckets.
 * When Shir o Khorshid's file holds no server entry, the Psiphon file with the most entries is copied in before the
 * start. A file that holds entries is never replaced (it keeps the fork's own CDN-scan and replay state). The copy is
 * written beside the target and renamed into place; a damaged copy is reset by the core on open.
 */
object PsiphonServerSeed {
    const val CORE_DIR = "ca.psiphon.PsiphonTunnel.tunnel-core"
    const val DB_FILE = "psiphon.boltdb"

    /**
     * Build 183 (Build 182 device test): Build 181 moved Psiphon to upstream 9544cec6 while the Shir o Khorshid fork still
     * merges upstream 4d6eb0e8. A data store written by the newer core and copied into the older one made the fork exit
     * (code 2, a Go panic) 0.3 s after start, right after the seed log line. A copy is only made when both programs are
     * built from the same upstream commit; these two constants must match scripts/engines/psiphon.sh (REV) and
     * scripts/engines/shirokhorshid.sh ("merges upstream …"), which PsiphonServerSeedTest checks.
     */
    const val PSIPHON_CORE_REV = "9544cec63f8d"
    const val SHIROKHORSHID_UPSTREAM_REV = "4d6eb0e8a7e9"

    /** Whether Psiphon's data store can be copied into the fork's (same upstream core). Pure. */
    fun coresCompatible(psiphonRev: String = PSIPHON_CORE_REV, forkUpstreamRev: String = SHIROKHORSHID_UPSTREAM_REV): Boolean {
        val n = minOf(psiphonRev.length, forkUpstreamRev.length)
        return n >= 7 && psiphonRev.take(n).equals(forkUpstreamRev.take(n), ignoreCase = true)
    }

    /** Marker of the one-time reset below, kept in the fork's data root. */
    const val RESET_MARKER = ".maximus-v105-store-reset"

    /**
     * Build 182 may have left a data store copied from the newer Psiphon core in the fork's data root, which makes the fork
     * exit on every start. Removes the fork's data store once (marker [RESET_MARKER]); the core builds a fresh one and
     * fetches its server list (through the first hop when chained). Returns true when a store was removed.
     */
    fun resetOnce(dataRoot: File): Boolean {
        val marker = File(dataRoot, RESET_MARKER)
        if (marker.exists()) return false
        val dir = datastore(dataRoot).parentFile
        val removed = dir != null && dir.isDirectory && (dir.listFiles()?.any { it.name.startsWith(DB_FILE) } == true)
        if (removed) dir?.listFiles()?.filter { it.name.startsWith(DB_FILE) }?.forEach { it.delete() }
        runCatching { dataRoot.mkdirs(); marker.writeText("1") }
        return removed
    }
    /** Server entries are stored as JSON objects; every one carries this field. */
    private val ENTRY = "\"ipAddress\":\"".toByteArray(Charsets.US_ASCII)

    sealed class Result {
        object HasServers : Result()
        object NoSource : Result()
        data class Seeded(val from: File, val entries: Int) : Result()
        data class Failed(val reason: String) : Result()
    }

    /** The data-store file under a `-dataRootDirectory`. */
    fun datastore(dataRoot: File): File = File(dataRoot, "$CORE_DIR/datastore/$DB_FILE")

    /**
     * Psiphon data roots that may hold server entries for an engine whose work directory is [workDir]
     * (`engines/<id>` for a direct start, `engines/chain/<id>` for a chain hop): direct Psiphon's and the chain's.
     */
    fun psiphonRoots(workDir: File): List<File> {
        val parent = workDir.absoluteFile.parentFile ?: return emptyList()
        val engines = if (parent.name == "chain") parent.parentFile ?: return emptyList() else parent
        return listOf(
            File(engines, "${PsiphonSidecar.ID}/${PsiphonSidecar.DATA_DIR}"),
            File(engines, "chain/${PsiphonSidecar.ID}/${PsiphonSidecar.DATA_DIR}")
        )
    }

    /** Server entries in a bolt [file], counted up to [limit]; 0 for a missing or unreadable file. */
    fun countEntries(file: File, limit: Int = 64): Int {
        if (!file.isFile || file.length() == 0L) return 0
        return runCatching {
            var count = 0
            val keep = ENTRY.size - 1
            val buf = ByteArray(64 * 1024 + keep)
            var carried = 0
            file.inputStream().use { input ->
                while (count < limit) {
                    val n = input.read(buf, carried, buf.size - carried)
                    if (n <= 0) break
                    val end = carried + n
                    var i = 0
                    while (i <= end - ENTRY.size && count < limit) {
                        var j = 0
                        while (j < ENTRY.size && buf[i + j] == ENTRY[j]) j++
                        if (j == ENTRY.size) { count++; i += ENTRY.size } else i++
                    }
                    // Keep the tail so a pattern split across two reads is still found.
                    carried = minOf(keep, end)
                    System.arraycopy(buf, end - carried, buf, 0, carried)
                }
            }
            count
        }.getOrDefault(0)
    }

    /** Copies the best of [sources] (data roots) into [target]'s data store when it holds no server entry. */
    fun seed(target: File, sources: List<File>): Result {
        val targetDb = datastore(target)
        if (countEntries(targetDb, limit = 1) > 0) return Result.HasServers
        val best = sources.map { datastore(it) }
            .filter { it.absolutePath != targetDb.absolutePath }
            .map { it to countEntries(it) }
            .filter { it.second > 0 }
            .maxWithOrNull(compareBy<Pair<File, Int>> { it.second }.thenBy { it.first.lastModified() })
            ?: return Result.NoSource
        return try {
            targetDb.parentFile?.mkdirs()
            val tmp = File(targetDb.parentFile, "$DB_FILE.seed")
            best.first.copyTo(tmp, overwrite = true)
            if (targetDb.exists() && !targetDb.delete()) {
                tmp.delete()
                return Result.Failed("the old data store could not be replaced")
            }
            if (!tmp.renameTo(targetDb)) {
                tmp.delete()
                return Result.Failed("the copy could not be moved into place")
            }
            Result.Seeded(best.first, best.second)
        } catch (e: Exception) {
            Result.Failed(e.javaClass.simpleName)
        }
    }
}
