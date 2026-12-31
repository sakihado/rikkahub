package me.rerere.rikkahub.data.ai.context.eval

import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/** One serial batch. Bound before every transport attempt, reconcile only from adopted, parsed usage. */
internal class Allowance(
    private val requests: Int = 300, private val input: Long = 8_000_000,
    private val output: Long = requests.toLong() * OUTPUT, seconds: Int = 300,
    private val receipts: File? = null, private val fixedInput: Long? = null,
    private val perRequest: Int = OUTPUT,
) {
    private val until = System.nanoTime() + seconds * 1_000_000_000L
    var attempts = 0
        private set
    var reserved = 0L
        private set
    var generated = 0L
        private set
    var pending = 0L
        private set
    var stopped = false
        private set

    init {
        check(receipts == null || receipts.createNewFile()) { "Never reopen an attempted batch" }
    }

    private fun record(line: String) {
        if (receipts != null) FileOutputStream(receipts, true).use {
            it.write("$line\n".toByteArray())
            it.fd.sync()
        }
    }

    @Synchronized fun reserve(bytes: Int, estimated: Int, cap: Int) {
        val bound = fixedInput ?: (bytes.toLong() + 4096)
        if (stopped || pending != 0L || attempts >= requests || System.nanoTime() >= until ||
            estimated !in 1..bound || reserved + bound > input || cap != perRequest || generated + cap > output) {
            stopped = true
            receipts?.parentFile?.resolve("stop")?.writeText(if (pending == 0L) "limit" else "unsettled")
            throw IOException("blocked")
        }
        attempts++
        pending = bound
        reserved += bound
        generated += cap
        record("reserve $attempts $bound $cap")
    }

    @Synchronized fun settle(used: Int?, emitted: Int?) {
        if (pending == 0L || used == null || used !in 1..pending || emitted == null || emitted !in 1..perRequest) {
            stopped = true
            throw IOException("unsettled")
        }
        record("settle $attempts $used $emitted")
        reserved -= pending - used
        generated -= perRequest - emitted
        pending = 0
    }
}
