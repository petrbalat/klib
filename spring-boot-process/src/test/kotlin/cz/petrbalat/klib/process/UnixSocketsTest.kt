package cz.petrbalat.klib.process

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import java.io.File
import java.net.SocketTimeoutException
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.ServerSocketChannel
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.milliseconds

class UnixSocketsTest {

    private lateinit var tempDir: File
    private lateinit var socket: File
    private var server: FakeUnixServer? = null

    @BeforeEach
    fun setUp() {
        // Krátká cesta pod /tmp kvůli limitu sun_path (103 bajtů na macOS).
        tempDir = Files.createTempDirectory(Path.of("/tmp"), "klib-ux-").toFile()
        socket = File(tempDir, "test.sock")
    }

    @AfterEach
    fun tearDown() {
        server?.close()
        tempDir.deleteRecursively()
    }

    @Test
    fun `queryUnixSocket přeskočí eventy a složí vícebajtové UTF-8 znaky přes hranici chunků`() = runBlocking {
        val longCzechText = "Příliš žluťoučký kůň úpěl ďábelské ódy 🚀 ".repeat(60)
        server = FakeUnixServer(socket) { ch, _ ->
            val event = """{"event":"async"}""" + "\n"
            val reply = "$longCzechText\n"
            val bytes = (event + reply).toByteArray(Charsets.UTF_8)
            // Záměrně rozdělíme po malých kusech včetně středu vícebajtových UTF-8 znaků.
            var offset = 0
            while (offset < bytes.size) {
                val len = minOf(7, bytes.size - offset)
                ch.write(ByteBuffer.wrap(bytes, offset, len))
                offset += len
            }
        }

        val result = queryUnixSocket(socket, """{"command":["get"]}""", timeout = 1_000.milliseconds) { line ->
            line.takeIf { !it.contains("\"async\"") }
        }
        assertEquals(longCzechText, result)
    }

    @Test
    fun `queryUnixSocket vyhodí NoSuchFileException pro chybějící socket a SocketTimeoutException při zamrznutí`(): Unit = runBlocking {
        assertFailsWith<NoSuchFileException> {
            queryUnixSocket(socket, "ping", timeout = 200.milliseconds) { it }
        }

        server = FakeUnixServer(socket) { _, _ ->
            Thread.sleep(1_500)
        }
        assertFailsWith<SocketTimeoutException> {
            queryUnixSocket(socket, "ping", timeout = 150.milliseconds) { it }
        }
    }

    private class FakeUnixServer(
        private val socketFile: File,
        private val handler: (java.nio.channels.SocketChannel, String) -> Unit,
    ) : AutoCloseable {
        private val serverChannel = ServerSocketChannel.open(StandardProtocolFamily.UNIX).apply {
            bind(UnixDomainSocketAddress.of(socketFile.toPath()))
        }

        init {
            Thread {
                while (serverChannel.isOpen) {
                    val client = runCatching { serverChannel.accept() }.getOrNull() ?: break
                    runCatching {
                        client.use { ch ->
                            val buf = ByteBuffer.allocate(1024)
                            val sb = StringBuilder()
                            while (true) {
                                val n = ch.read(buf)
                                if (n <= 0) break
                                buf.flip()
                                sb.append(Charsets.UTF_8.decode(buf))
                                buf.clear()
                                if ('\n' in sb) {
                                    handler(ch, sb.toString().substringBefore('\n'))
                                    break
                                }
                            }
                        }
                    }
                }
            }.apply { isDaemon = true; start() }
        }

        override fun close() {
            runCatching { serverChannel.close() }
            runCatching { socketFile.delete() }
        }
    }
}
