package com.example.vpn.agent

import java.io.InputStream
import java.io.OutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Backup of the agent's memory: one zip with `manifest.json`, `state.json` (policy, healer, tuner, derived tables),
 * `journal.jsonl` (every row of the hot store, canonical lines) and `archive/` (every archive segment, as is). Export never
 * changes anything; import only appends events the phone does not know yet (by uid) and then rebuilds the derived tables
 * from the whole journal, so importing the same backup twice changes nothing and nothing is ever removed. Pure JVM.
 *
 * Holds no address, UUID, password or SSID (see [AgentEvent]); still, the user decides where the file goes (the app opens
 * the system file picker).
 */
object AgentBackup {
    const val FORMAT = "maximus-agent-backup"
    const val VERSION = 1

    data class Summary(val events: Long, val segments: Int)

    fun export(out: OutputStream, store: JournalStore, archiver: JournalArchiver?, state: org.json.JSONObject, now: Long,
               appVersion: String = ""): Summary {
        var events = 0L
        var segments = 0
        ZipOutputStream(out).use { zip ->
            zip.putNextEntry(ZipEntry("state.json")); zip.write(state.toString().toByteArray(Charsets.UTF_8)); zip.closeEntry()
            zip.putNextEntry(ZipEntry("journal.jsonl"))
            var after = 0L
            while (true) {
                val batch = store.scan(after, 2_000)
                if (batch.isEmpty()) break
                batch.forEach { zip.write(canonicalLine(it).toByteArray(Charsets.UTF_8)); events++ }
                after = batch.last().seq
            }
            zip.closeEntry()
            archiver?.segments()?.forEach { f ->
                zip.putNextEntry(ZipEntry("archive/${f.name}")); f.inputStream().use { it.copyTo(zip) }; zip.closeEntry(); segments++
            }
            val manifest = org.json.JSONObject().put("format", FORMAT).put("version", VERSION).put("createdAt", now)
                .put("hotEvents", events).put("segments", segments).put("app", appVersion)
            zip.putNextEntry(ZipEntry("manifest.json")); zip.write(manifest.toString().toByteArray(Charsets.UTF_8)); zip.closeEntry()
        }
        return Summary(events, segments)
    }

    /** Every event in a backup (hot journal and archive segments). Unknown entries are skipped. */
    fun read(input: InputStream): List<AgentEvent> {
        val out = mutableListOf<AgentEvent>()
        var formatOk = false
        ZipInputStream(input).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val name = entry.name
                when {
                    name == "manifest.json" -> formatOk = runCatching {
                        org.json.JSONObject(zip.readBytes().toString(Charsets.UTF_8)).optString("format") == FORMAT
                    }.getOrDefault(false)
                    name == "journal.jsonl" -> lines(zip.readBytes().inputStream(), out)
                    name.startsWith("archive/") && name.endsWith(".jsonl.gz") && !name.contains("..") ->
                        lines(GZIPInputStream(zip.readBytes().inputStream()), out)
                }
            }
        }
        require(formatOk) { "not a MAXIMUS agent backup" }
        return out
    }

    private fun lines(input: InputStream, out: MutableList<AgentEvent>) {
        input.bufferedReader(Charsets.UTF_8).useLines { seq ->
            seq.filter { it.isNotBlank() }.forEach { line ->
                runCatching { AgentEvent.fromJson(org.json.JSONObject(line)) }.getOrNull()?.let(out::add)
            }
        }
    }
}
