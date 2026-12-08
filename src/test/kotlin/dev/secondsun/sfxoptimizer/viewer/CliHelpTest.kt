package dev.secondsun.sfxoptimizer.viewer

import java.io.ByteArrayOutputStream
import java.io.PrintStream
import kotlin.test.Test
import kotlin.test.assertTrue

class CliHelpTest {
    @Test
    fun helpFlagPrintsUsageAndExitsWithoutStartingServer() {
        val prevOut = System.out
        val capture = ByteArrayOutputStream()
        try {
            System.setOut(PrintStream(capture))
            main(arrayOf("--help"))
            main(arrayOf("-h"))
        } finally {
            System.setOut(prevOut)
        }
        val text = capture.toString()
        assertTrue(text.contains("--compile"), "Expected --compile in help output: $text")
        assertTrue(text.contains("--Werror"), "Expected --Werror in help output: $text")
        assertTrue(text.contains("--stats"), "Expected --stats in help output: $text")
    }
}
