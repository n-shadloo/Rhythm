/*
 * SPDX-FileCopyrightText: 2025-2027 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.util

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OrphanedLyricsCleanerTest {
    @get:Rule val tempFolder = TemporaryFolder()

    @Test fun noInventoryIsEvidenceOfDisposal() {
        val dir = tempFolder.newFolder("lyrics")
        val names = setOf("_________.json", "Deleted.ttml", "Old.srt", "live.lrc", "unknown")
        names.forEach { dir.resolve(it).writeText(it) }
        dir.resolve("review-v1").mkdir()
        repeat(2) {
            assertEquals(names, OrphanedLyricsCleaner.survivors(dir).map { it.readText() }.toSet())
        }
    }

    @Test fun absentDirectoryHasNothingToPreserve() {
        assertEquals(emptyList<Any>(), OrphanedLyricsCleaner.survivors(tempFolder.root.resolve("missing")))
    }
}
