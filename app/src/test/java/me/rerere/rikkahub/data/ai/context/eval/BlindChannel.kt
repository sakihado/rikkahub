package me.rerere.rikkahub.data.ai.context.eval

import kotlinx.coroutines.test.runTest
import me.rerere.rikkahub.data.repository.HistoryDatabase
import org.junit.Assume.assumeNotNull
import org.junit.Test
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.net.Socket
import kotlin.time.Duration.Companion.minutes

/** One authenticated loopback stream to the fixed exit. No credentials or model transport in Gradle. */
class BlindChannel {
    @Test fun supervised() {
        val port = System.getenv("C031_PORT")
        assumeNotNull(port)
        check(System.getenv("C031_KEY") == null && System.getenv("E2E_AIHUB_API_KEY") == null &&
            System.getenv("E2E_DEEPSEEK_API_KEY") == null)
        val directory = File(checkNotNull(System.getenv("C031_DIR")))
        val lane = checkNotNull(System.getenv("C031_WORKER"))
        Socket("127.0.0.1", checkNotNull(port).toInt()).use { socket ->
            socket.soTimeout = 660_000
            val out = DataOutputStream(socket.getOutputStream())
            val input = DataInputStream(socket.getInputStream())
            out.writeBytes(checkNotNull(System.getenv("C031_NONCE")))
            fun exchange(index: Int, body: String): String {
                val bytes = body.toByteArray()
                out.writeByte(index)
                out.writeInt(bytes.size)
                out.write(bytes)
                val size = input.readInt()
                check(size in 1..4 * 1024 * 1024)
                return ByteArray(size).also(input::readFully).decodeToString()
            }
            if (lane == "probe") {
                // Same official encoder, tool declarations, reasoning, adoption and usage. Empty desk, no history.
                runTest(timeout = 12.minutes) {
                    HistoryDatabase().use { db ->
                        db.create()
                        val profile = Profile.ASTRA
                        val trial = Trial(this, db, directory.resolve("journal"), Strategy.F, 64000,
                            exchange = { exchange(0, it) }, funds = profile.allowance(directory.resolve("receipts")),
                            profile = profile, snapshot = Snapshot(emptyMap(), emptySet()))
                        trial.start()
                        val answer = trial.turn("Do not call tools. Reply with just OK.")
                        check(answer.isNotBlank() && trial.endpoint.steps.single().calls.isEmpty())
                        trial.finish()
                    }
                }
            } else {
                val source = Snapshot.load(directory.resolve("snapshot.json").readBytes())
                val profile = when (lane) {
                    "flash" -> Profile.DEEPSEEK
                    "astra" -> Profile.ASTRA
                    else -> error("unknown trial pair")
                }
                val timing = System.getenv("C031_TIMING") == "1"
                require(!timing || profile.responses)
                val first = if (profile.responses) 3 else 1
                var control: List<Sent>? = null
                for (index in first..first + 1) runTest(timeout = 132.minutes) {
                    val delayFirst = timing && index == 4
                    val arm = if (index == first || delayFirst) Strategy.F else Strategy.EDGE
                    val steps = blindTrial(profile, arm, source, directory, index, control, delayFirst = delayFirst,
                        exchange = { body -> exchange(index, body) })
                    if (index == first && steps.isNotEmpty()) control = steps
                }
            }
            out.writeByte(255)
        }
    }
}
