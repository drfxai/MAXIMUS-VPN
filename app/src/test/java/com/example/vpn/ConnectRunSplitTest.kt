package com.example.vpn

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Iran rig, PR #381 (3 of 3 runs on the debug APK): a connect deadline or network handoff cancelling the connect job
 * while Aether was starting aborted ART with "Throwing new exception 'String cannot be cast to Boolean' with unexpected
 * pending exception: JobCancellationException" in RayVpnService$connectLocked$2.invokeSuspend. That one coroutine held
 * the whole connect (~1,900 lines): 103,566 dex code units, 767 registers and 1,085 try blocks, nearly all of it the
 * spill and restore code of ~50 live locals at every suspension point. The connect now runs as [RayVpnService]'s
 * ConnectRun, one suspend function per step, with the values steps share kept as properties of the run.
 */
class ConnectRunSplitTest {

    private fun source(path: String): String =
        listOf("src/main/java/com/example/$path", "app/src/main/java/com/example/$path").map { File(it) }
            .first { it.isFile }.readText()

    /** Bytecode length of every method in [bytes] (a .class file), by name. */
    private fun methodCodeLengths(bytes: ByteArray): Map<String, Int> {
        val inp = DataInputStream(bytes.inputStream())
        inp.readInt(); inp.readUnsignedShort(); inp.readUnsignedShort()
        val count = inp.readUnsignedShort()
        val utf = arrayOfNulls<String>(count)
        var i = 1
        while (i < count) {
            when (inp.readUnsignedByte()) {
                1 -> utf[i] = inp.readUTF()
                3, 4 -> inp.readInt()
                5, 6 -> { inp.readLong(); i++ }
                7, 8, 16, 19, 20 -> inp.readUnsignedShort()
                9, 10, 11, 12, 17, 18 -> inp.readInt()
                15 -> { inp.readUnsignedByte(); inp.readUnsignedShort() }
                else -> error("unknown constant pool tag")
            }
            i++
        }
        inp.readUnsignedShort(); inp.readUnsignedShort(); inp.readUnsignedShort()
        repeat(inp.readUnsignedShort()) { inp.readUnsignedShort() }
        fun members(collect: MutableMap<String, Int>?) {
            repeat(inp.readUnsignedShort()) {
                inp.readUnsignedShort()
                val name = utf[inp.readUnsignedShort()] ?: "?"
                inp.readUnsignedShort()
                repeat(inp.readUnsignedShort()) {
                    val attr = utf[inp.readUnsignedShort()]
                    val len = inp.readInt()
                    val body = ByteArray(len).also { inp.readFully(it) }
                    if (collect != null && attr == "Code") {
                        val code = DataInputStream(body.inputStream())
                        code.readUnsignedShort(); code.readUnsignedShort()
                        collect[name] = maxOf(collect[name] ?: 0, code.readInt())
                    }
                }
            }
        }
        members(null)
        return mutableMapOf<String, Int>().also { members(it) }
    }

    @Test fun noMethodOfTheVpnServiceIsAGiantStateMachineAgain() {
        val url = javaClass.classLoader!!.getResource("com/example/vpn/RayVpnService.class")!!
        if (url.protocol != "file") return // classes packed in a jar: nothing to list here
        val dir = File(url.toURI()).parentFile
        val classes = dir.listFiles { f -> f.name.startsWith("RayVpnService") && f.name.endsWith(".class") }!!.toList()
        assertTrue(classes.any { it.name == "RayVpnService\$ConnectRun.class" })
        // The old connect coroutine is gone: no lambda class of connectLocked carries its body any more.
        assertFalse(classes.any { it.name.startsWith("RayVpnService\$connectLocked\$") && it.length() > 20_000 })
        val sizes = classes.flatMap { f -> methodCodeLengths(f.readBytes()).map { (m, n) -> "${f.name}#$m" to n } }
        val largest = sizes.maxBy { it.second }
        // The split connect's largest step is ~5 KB of bytecode; the old single coroutine was many times that.
        assertTrue("largest method ${largest.first} has ${largest.second} bytes", largest.second < 16_000)
    }

    @Test fun theConnectRunsAsStepsAndKeepsItsCancellationRules() {
        val service = source("vpn/RayVpnService.kt")
        val connect = service.substringAfter("private suspend fun connectLocked(").substringBefore("private inner class ConnectRun(")
        assertTrue(connect.contains("ConnectRun(userProfile, smart, exclude, startedByUser, force, reuseSidecar, pinned, preverified, skipFirstWave).execute()"))
        val run = service.substringAfter("private inner class ConnectRun(").substringBefore("private fun afterFailedConnect()")
        val execute = run.substringAfter("suspend fun execute() {").substringBefore("/** A step of the run;")
        // A cancelled run tears down and rethrows; only other errors go to the failure handling.
        assertTrue(execute.indexOf("catch (e: CancellationException)") in 0 until execute.indexOf("catch (e: Exception)"))
        assertTrue(execute.substringAfter("catch (e: CancellationException)").substringBefore("catch (e: Exception)").contains("throw e"))
        // The steps' own catch-alls around suspending work (name lookup, profile validation) do not swallow a cancel.
        val resolve = run.substringAfter("resolveEndpoint(profile)").substringBefore("VlessValidator.validate(profile)")
        assertTrue(resolve.contains("if (e is CancellationException) throw e"))
        val validation = run.substringAfter("VlessValidator.validate(profile)").substringBefore("Profile validation error")
        assertTrue(validation.contains("if (e is CancellationException) throw e"))
        assertTrue(run.contains("private suspend fun onRunFailed(e: Exception)"))
        // A step ends the run by returning true; nothing returns to the old withContext label any more.
        assertFalse(run.contains("return@withContext"))
    }

    /**
     * The shape the run relies on: a step that is cancelled while it waits (a deadline during an engine start) ends the
     * run through the CancellationException branch, after teardown, and never reaches the failure handling or the
     * next step.
     */
    @Test fun aCancelDuringAStepTearsDownAndNeverRunsTheFailureHandling() = runBlocking {
        val events = CopyOnWriteArrayList<String>()
        class Run {
            suspend fun startEngine(): Boolean { events += "start"; delay(10_000); events += "started"; return false }
            suspend fun verify(): Boolean { events += "verify"; return false }
            suspend fun execute() {
                try {
                    if (startEngine()) return
                    if (verify()) return
                } catch (e: CancellationException) {
                    events += "teardown"
                    throw e
                } catch (e: Exception) {
                    events += "failed"
                }
            }
        }
        val scope = CoroutineScope(Job() + Dispatchers.Default)
        val job = scope.launch { withContext(Dispatchers.IO) { Run().execute() } }
        while ("start" !in events) delay(5)
        job.cancel()
        job.join()
        assertEquals(listOf("start", "teardown"), events.toList())
        assertTrue(job.isCancelled)
    }
}
