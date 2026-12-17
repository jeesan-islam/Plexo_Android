package app.plexo.android.download

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class LinkResolverTest {
    private val direct = "https://drive.usercontent.google.com/download?id=1AbC_d-E&export=download&confirm=t"

    @Test fun fileShareLink() {
        val r = LinkResolver.resolve("https://drive.google.com/file/d/1AbC_d-E/view?usp=sharing")
        assertEquals(direct, r.url)
        assertTrue(r.fromDrive)
    }

    @Test fun openAndUcForms() {
        assertEquals(direct, LinkResolver.resolve("https://drive.google.com/open?id=1AbC_d-E").url)
        assertEquals(direct, LinkResolver.resolve("https://drive.google.com/uc?export=download&id=1AbC_d-E").url)
        assertEquals(direct, LinkResolver.resolve("https://docs.google.com/uc?id=1AbC_d-E&export=download").url)
    }

    @Test fun surroundingSpacesAreIgnored() {
        assertEquals(direct, LinkResolver.resolve("  https://drive.google.com/file/d/1AbC_d-E/view \n").url)
    }

    @Test fun resourceKeyIsKept() {
        val r = LinkResolver.resolve("https://drive.google.com/file/d/1AbC_d-E/view?resourcekey=0-xyz_1")
        assertEquals("$direct&resourcekey=0-xyz_1", r.url)
    }

    @Test fun otherLinksPassThrough() {
        val r = LinkResolver.resolve("https://example.com/big.iso?token=1")
        assertEquals("https://example.com/big.iso?token=1", r.url)
        assertFalse(r.fromDrive)
    }

    @Test fun findsALinkInSharedText() {
        assertEquals("https://x.com/a.zip", LinkResolver.firstUrl("Look at this: https://x.com/a.zip."))
        assertEquals("http://x.com/b?q=1", LinkResolver.firstUrl("Title\nhttp://x.com/b?q=1 (cool)"))
        assertEquals(null, LinkResolver.firstUrl("no link here"))
        assertEquals(null, LinkResolver.firstUrl(null))
    }

    @Test fun foldersAndDocumentsAreRejected() {
        listOf(
            "https://drive.google.com/drive/folders/1AbC",
            "https://docs.google.com/document/d/1AbC/edit",
            "https://docs.google.com/spreadsheets/d/1AbC/edit",
        ).forEach {
            try {
                LinkResolver.resolve(it)
                fail("expected $it to be rejected")
            } catch (_: UnsupportedLinkException) {
            }
        }
    }
}
