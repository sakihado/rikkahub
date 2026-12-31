package me.rerere.rikkahub.data.ai.context.eval

import kotlinx.coroutines.test.runTest
import me.rerere.rikkahub.data.ai.context.eval.Exercise.*
import me.rerere.rikkahub.data.ai.context.eval.Strategy.*
import org.junit.Assume.assumeNotNull
import org.junit.Test
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.net.Socket
import kotlin.time.Duration.Companion.minutes

/** No upstream credentials or HTTP client here. One serial connection to the supervising process. */
class FlashBatch {
    @Test fun fixed() {
        val port = System.getenv("C071D_PORT")
        assumeNotNull(port)
        check(System.getenv("CONTEXT_DEEPSEEK_API_KEY") == null)
        val directory = File(checkNotNull(System.getenv("C071D_DIR")))
        val funds = Allowance(requests = 96, seconds = 1200, fixedInput = 1_000_000, input = 96_000_000,
            receipts = directory.resolve("receipts"))
        Socket("127.0.0.1", checkNotNull(port).toInt()).use { socket ->
            socket.soTimeout = 100_000
            val out = DataOutputStream(socket.getOutputStream())
            val input = DataInputStream(socket.getInputStream())
            out.writeBytes(checkNotNull(System.getenv("C071D_NONCE")))
            fun exchange(body: String): String {
                val bytes = body.toByteArray()
                out.writeInt(bytes.size)
                out.write(bytes)
                val size = input.readInt()
                check(size in 1..262144)
                return ByteArray(size).also(input::readFully).decodeToString()
            }
            val near = matrix.single { it.task == T2_NEAR }
            val open = matrix.single { it.task == T3_OPEN }
            // Reference the first F throughout, including the independent repeat after the two pairs.
            runTest(timeout = 21.minutes) {
                with(StrategyTrialTest()) {
                    exercise(open, F, funds, directory = directory, exchange = ::exchange, ordinal = 1, against = 1)
                    exercise(near.copy(arms = listOf(OFF)), OFF, funds, directory = directory, exchange = ::exchange,
                        ordinal = 2, against = 2)
                    var base: List<Sent>? = null
                    listOf(F, EDGE, EDGE, F).forEachIndexed { i, arm ->
                        val steps = exercise(near, arm, funds, base, directory = directory, exchange = ::exchange,
                            ordinal = i + 3, against = 3)
                        if (base == null) base = steps
                    }
                }
            }
            check(funds.pending == 0L)
            out.writeInt(0)
        }
    }
}
