package com.astra.player

import com.astra.player.model.FileSortField
import com.astra.player.model.FileSortSpec
import com.astra.player.model.FileSorter
import com.astra.player.model.NasServerConfig
import com.astra.player.model.SortDirection
import com.astra.player.model.SourceProtocol
import com.astra.player.model.VirtualFile
import com.astra.player.player.DirectoryAncestorBuilder
import com.astra.player.player.DirectoryHistory
import com.astra.player.player.DirectoryNavEntry
import com.astra.player.player.ServerReachabilityProbe
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DirectoryHistoryAndReachabilityTest {

    @Test
    fun backAndForwardNavigationTruncatesForwardBranchOnNewPush() {
        var hist = DirectoryHistory().reset("Movies", "file:///sdcard/Movies")
        assertFalse(hist.canGoBack)
        assertFalse(hist.canGoForward)
        assertEquals("Movies", hist.current?.title)

        hist = hist.push("VR", "file:///sdcard/Movies/VR")
        hist = hist.push("Demo", "file:///sdcard/Movies/VR/Demo")
        assertTrue(hist.canGoBack)
        assertFalse(hist.canGoForward)
        assertEquals("Demo", hist.current?.title)

        // Back twice
        hist = hist.back()
        assertEquals("VR", hist.current?.title)
        assertTrue(hist.canGoBack)
        assertTrue(hist.canGoForward)

        hist = hist.back()
        assertEquals("Movies", hist.current?.title)
        assertFalse(hist.canGoBack)
        assertTrue(hist.canGoForward)

        // Forward once
        hist = hist.forward()
        assertEquals("VR", hist.current?.title)
        assertTrue(hist.canGoBack)
        assertTrue(hist.canGoForward)

        // Push a new sibling folder -> old "Demo" forward branch is truncated
        hist = hist.push("2D", "file:///sdcard/Movies/VR/2D")
        assertEquals("2D", hist.current?.title)
        assertTrue(hist.canGoBack)
        assertFalse(hist.canGoForward)

        hist = hist.back()
        assertEquals("VR", hist.current?.title)
        hist = hist.forward()
        assertEquals("2D", hist.current?.title)
    }

    @Test
    fun reachabilityProbeResolvesHostPortForRawAndUrlEndpoints() {
        val smb = NasServerConfig(
            id = "s1",
            name = "NAS",
            protocol = SourceProtocol.SMB,
            host = "192.168.1.10",
            port = 445,
            shareName = "media",
        )
        assertEquals("192.168.1.10" to 445, ServerReachabilityProbe.resolveEndpoint(smb))

        val webdavUrl = NasServerConfig(
            id = "w1",
            name = "DAV",
            protocol = SourceProtocol.WEBDAV,
            host = "https://nas.example.com:8443/dav",
            port = 80,
            useHttps = true,
        )
        assertEquals("nas.example.com" to 8443, ServerReachabilityProbe.resolveEndpoint(webdavUrl))

        val dlnaUrl = NasServerConfig(
            id = "d1",
            name = "DLNA",
            protocol = SourceProtocol.DLNA,
            host = "http://192.168.1.20:8200/rootDesc.xml",
            port = 8200,
        )
        assertEquals("192.168.1.20" to 8200, ServerReachabilityProbe.resolveEndpoint(dlnaUrl))
    }

    @Test
    fun reachabilityProbeReturnsFalseQuicklyForUnreachablePort() {
        val offline = NasServerConfig(
            id = "offline-1",
            name = "Offline NAS",
            protocol = SourceProtocol.SMB,
            host = "127.0.0.1",
            port = 1,
            shareName = "share",
        )
        assertFalse(ServerReachabilityProbe.isReachable(offline, timeoutMs = 200))
    }

    @Test
    fun fileSorterSupportsNaturalNameCreatedModifiedSizeAndKeepsFoldersFirst() {
        val dirZ = VirtualFile("file:///z", "Z_Folder", "file:///", SourceProtocol.LOCAL, true, -1L, lastModifiedMs = 100L, createdMs = 500L)
        val dirA = VirtualFile("file:///a", "A_Folder", "file:///", SourceProtocol.LOCAL, true, -1L, lastModifiedMs = 900L, createdMs = 100L)
        val v10 = VirtualFile("file:///ep10.mp4", "ep10.mp4", "file:///", SourceProtocol.LOCAL, false, 3000L, lastModifiedMs = 200L, createdMs = 800L)
        val v2 = VirtualFile("file:///ep2.mp4", "ep2.mp4", "file:///", SourceProtocol.LOCAL, false, 1000L, lastModifiedMs = 900L, createdMs = 300L)
        val v1 = VirtualFile("file:///ep1.mp4", "ep1.mp4", "file:///", SourceProtocol.LOCAL, false, 5000L, lastModifiedMs = 500L, createdMs = 100L)
        val raw = listOf(v10, dirZ, v2, dirA, v1)

        // Natural name ASC: folders first (A, Z), then ep1 < ep2 < ep10
        assertEquals(
            listOf("A_Folder", "Z_Folder", "ep1.mp4", "ep2.mp4", "ep10.mp4"),
            FileSorter.sortEntries(raw, FileSortSpec(FileSortField.NAME, SortDirection.ASC)).map { it.name },
        )

        // Natural name DESC: folders still first (Z, A), then ep10 > ep2 > ep1
        assertEquals(
            listOf("Z_Folder", "A_Folder", "ep10.mp4", "ep2.mp4", "ep1.mp4"),
            FileSorter.sortEntries(raw, FileSortSpec(FileSortField.NAME, SortDirection.DESC)).map { it.name },
        )

        // Created time DESC (newest created first): folders (Z=500, A=100), files (ep10=800, ep2=300, ep1=100)
        assertEquals(
            listOf("Z_Folder", "A_Folder", "ep10.mp4", "ep2.mp4", "ep1.mp4"),
            FileSorter.sortEntries(raw, FileSortSpec(FileSortField.CREATED_TIME, SortDirection.DESC)).map { it.name },
        )

        // Modified time DESC (newest modified first): folders (A=900, Z=100), files (ep2=900, ep1=500, ep10=200)
        assertEquals(
            listOf("A_Folder", "Z_Folder", "ep2.mp4", "ep1.mp4", "ep10.mp4"),
            FileSorter.sortEntries(raw, FileSortSpec(FileSortField.MODIFIED_TIME, SortDirection.DESC)).map { it.name },
        )

        // File size DESC: folders stay first, files ordered ep1(5000) > ep10(3000) > ep2(1000)
        assertEquals(
            listOf("ep1.mp4", "ep10.mp4", "ep2.mp4"),
            FileSorter.sortEntries(raw, FileSortSpec(FileSortField.SIZE, SortDirection.DESC)).filter { !it.isDirectory }.map { it.name },
        )
    }

    @Test
    fun ancestorBuilderSeedsLocalSmbWebDavAndDlnaChainsForBackAndForward() {
        val localRoots = listOf(
            "本机存储根目录" to "file:///storage/emulated/0",
            "本机 Movies" to "file:///storage/emulated/0/Movies",
        )
        val localChain = DirectoryAncestorBuilder.buildChain(
            targetUri = "file:///storage/emulated/0/Movies/VR/Demo%20Scene",
            targetTitle = "Demo Scene",
            protocol = SourceProtocol.LOCAL,
            localRoots = localRoots,
        )
        assertEquals(
            listOf(
                DirectoryNavEntry("本机 Movies", "file:///storage/emulated/0/Movies"),
                DirectoryNavEntry("VR", "file:///storage/emulated/0/Movies/VR"),
                DirectoryNavEntry("Demo Scene", "file:///storage/emulated/0/Movies/VR/Demo%20Scene"),
            ),
            localChain,
        )

        var hist = DirectoryHistory().seed(localChain)
        assertTrue(hist.canGoBack)
        assertFalse(hist.canGoForward)
        assertEquals("Demo Scene", hist.current?.title)
        hist = hist.back()
        assertEquals("VR", hist.current?.title)
        assertTrue(hist.canGoBack)
        assertTrue(hist.canGoForward)
        hist = hist.back()
        assertEquals("本机 Movies", hist.current?.title)
        assertFalse(hist.canGoBack)
        hist = hist.forward()
        assertEquals("VR", hist.current?.title)

        val smbServer = NasServerConfig(
            id = "nas1",
            name = "HomeNAS",
            protocol = SourceProtocol.SMB,
            host = "192.168.1.20",
            shareName = "Media",
        )
        val smbChain = DirectoryAncestorBuilder.buildChain(
            targetUri = "smb://nas1/Media/8K/Concert",
            targetTitle = "Concert",
            protocol = SourceProtocol.SMB,
            server = smbServer,
        )
        assertEquals(
            listOf(
                DirectoryNavEntry("HomeNAS", "smb://nas1/Media"),
                DirectoryNavEntry("8K", "smb://nas1/Media/8K"),
                DirectoryNavEntry("Concert", "smb://nas1/Media/8K/Concert"),
            ),
            smbChain,
        )

        val webdavServer = NasServerConfig(
            id = "dav1",
            name = "CloudDAV",
            protocol = SourceProtocol.WEBDAV,
            host = "nas.local",
            basePath = "/",
        )
        val davChain = DirectoryAncestorBuilder.buildChain(
            targetUri = "webdav://dav1/Movies/Sub%2B1/Test",
            targetTitle = "Test",
            protocol = SourceProtocol.WEBDAV,
            server = webdavServer,
        )
        assertEquals(
            listOf(
                DirectoryNavEntry("CloudDAV", "webdav://dav1/"),
                DirectoryNavEntry("Movies", "webdav://dav1/Movies"),
                DirectoryNavEntry("Sub+1", "webdav://dav1/Movies/Sub%2B1"),
                DirectoryNavEntry("Test", "webdav://dav1/Movies/Sub%2B1/Test"),
            ),
            davChain,
        )

        val dlnaServer = NasServerConfig(
            id = "dlna1",
            name = "MiniDLNA",
            protocol = SourceProtocol.DLNA,
            host = "192.168.1.30",
        )
        val dlnaChain = DirectoryAncestorBuilder.buildChain(
            targetUri = "dlna://dlna1/64$1",
            targetTitle = "Folders",
            protocol = SourceProtocol.DLNA,
            server = dlnaServer,
        )
        assertEquals(
            listOf(
                DirectoryNavEntry("MiniDLNA", "dlna://dlna1/0"),
                DirectoryNavEntry("Folders", "dlna://dlna1/64$1"),
            ),
            dlnaChain,
        )
    }
}
