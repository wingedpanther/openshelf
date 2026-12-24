package io.github.wingedpanther.openshelf

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AboutTest {
    private val md = """
        <p align="center">
          <img src="docs/logo.png" width="120">
        </p>

        # SmartPlayer

        [![Build](https://img.shields.io/badge/build-passing-green)](https://ci) [![Stars](https://img.shields.io/github/stars/o/r)](https://github.com/o/r)

        [English](README.md) | [中文](README_zh.md)

        <!-- a comment
        over two lines -->

        A **video player** for Android TV
        with [subtitle](https://example.com) support.

        > [!TIP]
        > Works with a remote.\

        ## Screenshots
        ![shot](docs/shot.png)

        ## Features
        - Plays MKV &amp; MP4
        * Remembers where you stopped

        Read the [guide][] first.

        ```bash
        ./gradlew assembleRelease
        ```

        | Key | Action |
        |-----|--------|
        | OK  | Play   |

        [ref]: https://example.com
    """.trimIndent()

    @Test fun theReadmeBecomesPlainText() {
        val text = GitHub.readable(md, "SmartPlayer")
        assertEquals(
            "A video player for Android TV with subtitle support.\n\nWorks with a remote.\n\nFeatures\n• Plays MKV & MP4\n• Remembers where you stopped\n\nRead the guide first.",
            text,
        )
    }

    @Test fun longReadmesAreCutAtAParagraph() {
        val long = (1..40).joinToString("\n\n") { "Paragraph $it " + "word ".repeat(30) }
        val text = GitHub.readable(long, "X", limit = 1000)
        assertTrue(text.length <= 1002)
        assertTrue(text.endsWith("\n…"))
        assertFalse(text.contains("Paragraph 40"))
    }

    @Test fun focusFindsTheRowAfterTheListChanges() {
        val mine = listOf("a", "b")
        assertEquals(2, rowIndex("b", mine, listOf("x")))
        assertEquals(4, rowIndex("x", mine, listOf("x")))
        assertEquals(3, rowIndex("x", emptyList(), listOf("x")))
        assertNull(rowIndex("z", mine, listOf("x")))
    }
}
