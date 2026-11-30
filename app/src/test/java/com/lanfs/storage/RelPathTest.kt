package com.lanfs.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class RelPathTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun normalizesSlashesAndDots() {
        assertEquals("a/b/c", RelPath.parse("/a//b/./c/").toString())
        assertTrue(RelPath.parse("")!!.isRoot)
        assertTrue(RelPath.parse(null)!!.isRoot)
        assertTrue(RelPath.parse("/")!!.isRoot)
        assertEquals("照片/2024 夏天", RelPath.parse("照片/2024 夏天").toString())
    }

    @Test fun rejectsTraversal() {
        for (bad in listOf("..", "../etc", "a/../../b", "a/..", "a\\..\\b", "a\u0000b", "..\\x")) {
            assertNull("should reject '$bad'", RelPath.parse(bad))
        }
    }

    @Test fun allowsDotsInsideNames() {
        assertEquals("..hidden/a..b/...", RelPath.parse("..hidden/a..b/...").toString())
    }

    @Test fun parentAndChild() {
        val p = RelPath.parse("a/b")!!
        assertEquals("a", p.parent.toString())
        assertEquals("a/b/c.jpg", p.child("c.jpg").toString())
        assertNull(RelPath.ROOT.parent)
    }

    @Test fun fileStorageBlocksSymlinkEscape() {
        val outside = tmp.newFolder("outside").also { File(it, "secret.txt").writeText("x") }
        val root = tmp.newFolder("root")
        Files.createSymbolicLink(File(root, "link").toPath(), outside.toPath())
        val storage = FileStorage(root)
        assertNull(storage.stat(RelPath.parse("link/secret.txt")!!))
        assertNull(storage.list(RelPath.parse("link")!!))
    }
}
