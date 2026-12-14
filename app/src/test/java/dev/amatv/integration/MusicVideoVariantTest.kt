package dev.amatv.integration

import dev.amatv.model.CatalogKind
import dev.amatv.model.Destination
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MusicVideoVariantTest {
    @Test
    fun unprotectedSizeIgnoresHdcpVariants() {
        val master = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=438581,CODECS="avc1.64001f",HDCP-LEVEL=NONE,RESOLUTION=480x270
            a.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=2481741,CODECS="avc1.64001f",HDCP-LEVEL=NONE,RESOLUTION=864x486
            b.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=9696720,CODECS="avc1.640028",HDCP-LEVEL=TYPE-0,RESOLUTION=1920x1080
            c.m3u8
        """.trimIndent()
        assertEquals(864 to 486, AppleMusicVideoResolver.unprotectedMaxSize(master.lineSequence()))
        assertNull(AppleMusicVideoResolver.unprotectedMaxSize(sequenceOf(
            "#EXT-X-STREAM-INF:BANDWIDTH=1,HDCP-LEVEL=TYPE-0,RESOLUTION=1920x1080")))
    }

    @Test
    fun videosArePlayableWithoutAVideoTab() {
        val capabilities = CatalogPresentationCapabilities(NativeMediaCapabilities(), videoRendererInstalled = true)
        assertTrue(capabilities.canOpenResourceType("music-videos"))
        assertFalse(capabilities.supports(Destination.Videos))
        assertFalse(CatalogPresentationCapabilities(NativeMediaCapabilities()).canOpenResourceType("music-videos"))
        assertEquals(CatalogKind.MusicVideo, CatalogKind.valueOf("MusicVideo"))
    }
}
