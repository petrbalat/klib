package cz.petrbalat.klib.process

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class HealthProbesTest {

    @TempDir
    lateinit var dir: File

    private fun run(restarts: Int = 0, logFile: File? = null) =
        ProcessRun("test", logFile, ProcessHandle.current(), restarts)

    @Test
    fun `responds převádí Boolean na Healthy nebo Unhealthy`() = runBlocking {
        var healthy = true
        val probe = responds { healthy }.attach(run())

        assertEquals(ProbeResult.Healthy, probe.check())
        healthy = false
        assertIs<ProbeResult.Unhealthy>(probe.check())
    }

    @Test
    fun `progresses - první vzorek úspěch, stejný neúspěch, změna úspěch, null neúspěch bez přepsání`() = runBlocking {
        var value: Any? = 1.0
        val healthProbe = progresses { value }
        val firstRun = healthProbe.attach(run(restarts = 0))

        assertEquals(ProbeResult.Healthy, firstRun.check())
        assertIs<ProbeResult.Unhealthy>(firstRun.check()).also {
            assertEquals("no progress (stuck at 1.0)", it.reason)
        }

        // null je neúspěch, ale nesmí smazat poslední známou hodnotu 1.0
        value = null
        assertEquals(ProbeResult.Unhealthy("sample is null"), firstRun.check())
        value = 1.0
        assertIs<ProbeResult.Unhealthy>(firstRun.check())

        value = 2.0
        assertEquals(ProbeResult.Healthy, firstRun.check())

        // nový běh přes attach nezná předchozí vzorek 2.0
        val secondRun = healthProbe.attach(run(restarts = 1))
        assertEquals(ProbeResult.Healthy, secondRun.check())
    }

    @Test
    fun `fileActivity - růst, beze změny, zkrácení, chybějící a znovu vytvořený soubor`() = runBlocking {
        val file = File(dir, "player.log")
        val probe = fileActivity(file).attach(run())

        // chybějící soubor je neúspěch
        assertIs<ProbeResult.Unhealthy>(probe.check())

        // vytvoření / růst → úspěch
        file.writeText("line1\n")
        assertEquals(ProbeResult.Healthy, probe.check())

        // beze změny → neúspěch
        assertIs<ProbeResult.Unhealthy>(probe.check())

        // úprava jen mtime bez změny velikosti → úspěch
        Files.setLastModifiedTime(file.toPath(), FileTime.from(Instant.now().plusSeconds(10)))
        assertEquals(ProbeResult.Healthy, probe.check())

        // zkrácení (rotace) → úspěch
        file.writeText("x")
        assertEquals(ProbeResult.Healthy, probe.check())
        assertIs<ProbeResult.Unhealthy>(probe.check())

        // smazání → neúspěch, pak nové vytvoření se stejnou délkou a jiným mtime → úspěch
        file.delete()
        assertIs<ProbeResult.Unhealthy>(probe.check())
        file.writeText("y")
        Files.setLastModifiedTime(file.toPath(), FileTime.from(Instant.now().plusSeconds(20)))
        assertEquals(ProbeResult.Healthy, probe.check())
    }

    @Test
    fun `onClose zavolá close delegáta i přidaný úklid`() {
        val calls = mutableListOf<String>()
        val base = HealthProbe {
            object : RunProbe {
                override suspend fun check() = ProbeResult.Healthy
                override fun close() {
                    calls += "delegate"
                }
            }
        }
        val wrapped = base.onClose { calls += "cleanup" }

        val runProbe = wrapped.attach(run())
        assertEquals(ProbeResult.Healthy, runBlocking { runProbe.check() })
        runProbe.close()

        assertEquals(listOf("delegate", "cleanup"), calls)
        assertTrue(outputActivity().onClose {}.containsOutputActivity())
    }
}
