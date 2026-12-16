package com.rumi.hermesvoice.watch

import java.io.File
import java.security.MessageDigest

/**
 * R146 R2: the byte identity of everything a Watch fixture producer's output depends on, read from this run's own staged source tree:
 * core and Watch sources (main and test) and the Gradle files that build them. Each exported Watch fixture carries it, and its Phone
 * consumer (phone R146ProducerScope, the same function) refuses an absent, stale or foreign fixture as a Setup failure, never a PASS.
 * Digest: SHA-256 over sorted "path\u0000sha256(bytes)\n" lines, paths relative to the project root with '/' separators.
 */
internal object R146ProducerScope {
    private val FILES = listOf("build.gradle.kts", "settings.gradle.kts", "gradle.properties", "core/build.gradle.kts", "watch/build.gradle.kts")
    private val TREES = listOf("core/src", "watch/src")

    fun root(): File = generateSequence(File("").absoluteFile) { it.parentFile }
        .firstOrNull { File(it, "settings.gradle.kts").isFile && File(it, "watch/build.gradle.kts").isFile && File(it, "core/build.gradle.kts").isFile }
        ?: error("R146 producer scope: no project root above ${File("").absolutePath}")

    /** (digest, file count) of the producer scope under [base]. */
    fun digest(base: File = root()): Pair<String, Int> {
        val files = FILES.map { File(base, it).also { f -> check(f.isFile) { "R146 producer scope: missing $f" } } } +
            TREES.flatMap { t -> File(base, t).also { d -> check(d.isDirectory) { "R146 producer scope: missing $d" } }.walkTopDown().filter { it.isFile }.toList() }
        val lines = files.map { it.relativeTo(base).invariantSeparatorsPath to hex(it.readBytes()) }.sortedBy { it.first }
        check(lines.map { it.first }.toSet().size == lines.size) { "R146 producer scope: duplicate path" }
        return hex(lines.joinToString("") { "${it.first}\u0000${it.second}\n" }.toByteArray(Charsets.UTF_8)) to lines.size
    }

    private fun hex(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
}
