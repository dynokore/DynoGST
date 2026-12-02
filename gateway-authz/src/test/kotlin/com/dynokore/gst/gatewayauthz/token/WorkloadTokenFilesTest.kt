package com.dynokore.gst.gatewayauthz.token

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class WorkloadTokenFilesTest {
    @TempDir
    lateinit var dir: Path

    private fun files(max: Int = 8192) = WorkloadTokenFiles(dir, max)

    @Test
    fun `INV-AC-31678 the content is returned with one final line end removed`() {
        Files.writeString(dir.resolve("access-svc"), "abc.def\n")
        Files.writeString(dir.resolve("console-bff"), "ghi\r\n")
        Files.writeString(dir.resolve("plain"), "jkl")
        files().read("access-svc") shouldBe "abc.def"
        files().read("console-bff") shouldBe "ghi"
        files().read("plain") shouldBe "jkl"
    }

    @Test
    fun `INV-AC-31678 an audience that is not a whole lower-case DNS label is refused`() {
        Files.writeString(dir.resolve("access-svc"), "abc")
        listOf(
            "Access-Svc",
            "../access-svc",
            "access-svc/",
            "a/b",
            "access svc",
            "access-svc\n",
            "",
            "1abc",
            "a".repeat(64),
        ).forEach { files().read(it) shouldBe null }
        files().read(null) shouldBe null
        files().read("a".repeat(63)) shouldBe null // a valid name, no file
    }

    @Test
    fun `INV-AC-31678 the size limit counts the content without the line end`() {
        Files.writeString(dir.resolve("a"), "x".repeat(8192) + "\n")
        files().read("a") shouldBe "x".repeat(8192)
        Files.writeString(dir.resolve("a"), "x".repeat(8193))
        files().read("a") shouldBe null
        Files.writeString(dir.resolve("a"), "x".repeat(100))
        files(100).read("a") shouldBe "x".repeat(100)
        Files.writeString(dir.resolve("a"), "x".repeat(101))
        files(100).read("a") shouldBe null
    }

    @Test
    fun `INV-AC-31678 whitespace, control characters, malformed bytes and empty content are refused`() {
        val nbsp = "a${Char(0xA0)}b"
        val lineSeparator = "a${Char(0x2028)}b"
        listOf("", "\n", " ", "a b", "a\tb", "a\u0000b", nbsp, lineSeparator, "a\nb", "a\u007fb").forEach {
            Files.writeString(dir.resolve("a"), it)
            files().read("a") shouldBe null
        }
        Files.write(dir.resolve("a"), byteArrayOf(0x61, 0xC3.toByte()))
        files().read("a") shouldBe null
    }

    @Test
    fun `INV-AC-31678 a directory, a missing file and a link out of the directory are refused`() {
        Files.createDirectory(dir.resolve("adir"))
        files().read("adir") shouldBe null
        files().read("missing") shouldBe null
        val outsideDir = Files.createTempDirectory("outside")
        val outside = outsideDir.resolve("secret")
        Files.writeString(outside, "outside")
        Files.createSymbolicLink(dir.resolve("linked"), outside)
        files().read("linked") shouldBe null
        // a link to a file inside the directory (a kubelet projection uses ..data links) is followed
        Files.writeString(dir.resolve("real"), "inside")
        Files.createDirectory(dir.resolve("..data-1"))
        Files.writeString(dir.resolve("..data-1").resolve("proj"), "projected")
        Files.createSymbolicLink(dir.resolve("proj"), Path.of("..data-1/proj"))
        files().read("proj") shouldBe "projected"
        Files.createSymbolicLink(dir.resolve("alias"), Path.of("real"))
        files().read("alias") shouldBe "inside"
        Files.delete(outside)
        Files.delete(outsideDir)
    }
}
