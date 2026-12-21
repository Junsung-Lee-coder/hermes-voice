package com.rumi.hermesvoice.phone

import java.io.File
import java.security.MessageDigest

/**
 * R146 R2: the consumer's copy of the Watch producer-scope digest (watch R146ProducerScope, the same function), computed over this run's
 * own staged source tree: core and Watch sources (main and test) and the Gradle files that build them. A Watch fixture is consumed only
 * when the provenance its producer embedded names exactly this scope; absent, stale or foreign input is a Setup failure, never a PASS.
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

    /**
     * The runner-uploaded Watch fixture [name] of this run (TEMP's parent is the run's own fresh slot), accepted only with [schema] and a
     * producer provenance equal to this run's scope. Prints the consumed bytes' SHA-256 and the consumer's own scope for the post-run audit.
     */
    fun fixture(name: String, schema: String, setup: (String) -> Throwable): org.json.JSONObject {
        val temp = System.getenv("TEMP") ?: throw setup("owned native TEMP missing")
        val file = File(temp).parentFile.resolve(name)
        if (!file.isFile) throw setup("absent Watch producer fixture $name: this consumer needs the runner's same-run export (a plain module run is NOT_RUN)")
        val bytes = file.readBytes()
        println("R146_CONSUMED_" + name + "_SHA256=" + hex(bytes))
        val j = org.json.JSONObject(String(bytes, Charsets.UTF_8))
        if (j.optString("schema") != schema) throw setup("not a $schema fixture: $name")
        val (scope, count) = digest()
        println("R146_CONSUMER_SCOPE_" + name + "_SHA256=" + scope + " files=" + count)
        val p = j.optJSONObject("producer") ?: throw setup("Watch fixture $name carries no producer provenance")
        if (p.optString("scope_sha256") != scope || p.optInt("scope_files", -1) != count)
            throw setup("stale or foreign Watch fixture $name: its producer scope ${p.optString("scope_sha256")} (${p.optInt("scope_files", -1)} files) is not this run's $scope ($count files)")
        return j
    }

    private fun hex(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
}
