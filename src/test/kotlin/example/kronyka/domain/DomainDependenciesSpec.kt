package example.kronyka.domain

import example.kronyka.domain.model.AuthException
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import java.nio.file.Path

class DomainDependenciesSpec : FunSpec({
    test("compiled domain classes depend only on the domain, Kotlin and permitted JDK packages") {
        val classes = Path.of(AuthException::class.java.protectionDomain.codeSource.location.toURI())
        val domain = classes.resolve("example/kronyka/domain")
        val jdeps = Path.of(System.getProperty("java.home"), "bin", "jdeps")
        val process = ProcessBuilder(
            jdeps.toString(), "-verbose:class", "-filter:none", "--ignore-missing-deps", domain.toString()
        ).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        process.waitFor() shouldBe 0

        val allowed = listOf("example.kronyka.domain.", "kotlin.", "java.lang.", "java.nio.charset.", "java.security.", "java.util.")
        val dependency = Regex("""^\s+example\.kronyka\.domain\.\S+\s+->\s+(\S+)""")
        val references = output.lineSequence().mapNotNull(dependency::find).toList()
        (references.isNotEmpty()) shouldBe true
        references.filter { match -> allowed.none(match.groupValues[1]::startsWith) }
            .map { it.value.trim() }
            .shouldBeEmpty()
    }
})
