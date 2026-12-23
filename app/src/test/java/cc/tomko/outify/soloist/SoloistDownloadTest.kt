package cc.tomko.outify.soloist

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

class SoloistDownloadTest {
    @Test fun sha256IsTheHexDigestOfTheFile() {
        val file = File.createTempFile("soloist", ".test").apply { writeText("abc"); deleteOnExit() }
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", SoloistDownload.sha256(file))
    }
}
