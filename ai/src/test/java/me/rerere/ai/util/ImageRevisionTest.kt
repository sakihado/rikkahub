package me.rerere.ai.util

import java.nio.file.Files
import java.nio.file.StandardCopyOption
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ImageRevisionTest {
    @get:Rule val root = TemporaryFolder()

    @Test
    fun `replacing an image with identical size and timestamp invalidates both encoding and measurement`() {
        val file = root.newFile("image.png").apply { writeText("one") }
        val uri = file.toURI().toString()
        fun key() = imageCacheKey(file, 512, 1000000, 85)
        val originalKey = key()
        val revision = AndroidRequestFiles.mediaRevision(uri)
        assertNotNull(originalKey)
        assertNotNull(revision)
        val replacement = root.newFile("new.png").apply { writeText("two") }
        Files.setLastModifiedTime(replacement.toPath(), Files.getLastModifiedTime(file.toPath()))
        assertEquals(file.lastModified(), replacement.lastModified())
        Files.move(replacement.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        assertNotEquals(revision, AndroidRequestFiles.mediaRevision(uri))
        assertNotEquals(originalKey, key())
        Files.delete(file.toPath())
        assertNull(key())
    }
}
