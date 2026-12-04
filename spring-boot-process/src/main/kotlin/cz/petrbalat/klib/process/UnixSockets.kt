package cz.petrbalat.klib.process

import cz.petrbalat.klib.jdk.virtualThreadDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull
import java.io.EOFException
import java.io.File
import java.net.SocketTimeoutException
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.ClosedByInterruptException
import java.nio.channels.SocketChannel
import java.nio.file.NoSuchFileException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private val unixSocketSeq = AtomicInteger()

/**
 * Unikátní cesta pro Unix domain socket v [dir] (krátký název kvůli limitu `sun_path`
 * 103/107 bajtů na macOS a Linuxu).
 */
fun newUnixSocketFile(
    prefix: String = "klib-ipc",
    dir: File = File(System.getProperty("java.io.tmpdir")),
): File = File(dir, "$prefix-${unixSocketSeq.incrementAndGet()}.sock")

/**
 * Odešle jednořádkový [request] na Unix domain [socket] a čeká na první odpovědní řádek,
 * pro který [select] vrátí nenulovou hodnotu (ostatní řádky, např. asynchronní eventy, přeskočí).
 *
 * Běží na [virtualThreadDispatcher] přes `runInterruptible` — při timeoutu nebo zrušení korutiny
 * se kanál okamžitě zavře i u zablokovaného či `SIGSTOP`nutého procesu.
 */
suspend fun <R : Any> queryUnixSocket(
    socket: File,
    request: String,
    timeout: Duration = 2.seconds,
    select: (line: String) -> R?,
): R {
    require(timeout.isPositive() && timeout.isFinite()) { "timeout must be positive and finite" }
    if (!socket.exists()) throw NoSuchFileException(socket.path)

    return withTimeoutOrNull(timeout) {
        try {
            runInterruptible(virtualThreadDispatcher) {
                SocketChannel.open(UnixDomainSocketAddress.of(socket.toPath())).use { channel ->
                    val payload = (request.trimEnd('\n') + "\n").toByteArray(Charsets.UTF_8)
                    val outBuf = ByteBuffer.wrap(payload)
                    while (outBuf.hasRemaining()) {
                        channel.write(outBuf)
                    }

                    Channels.newInputStream(channel).bufferedReader(Charsets.UTF_8).useLines { lines ->
                        lines.firstNotNullOfOrNull(select)
                            ?: throw EOFException("Unix socket ${socket.path} closed without matching response")
                    }
                }
            }
        } catch (e: ClosedByInterruptException) {
            currentCoroutineContext().ensureActive()
            throw e
        }
    } ?: throw SocketTimeoutException("Unix socket ${socket.path} timed out after $timeout")
}
