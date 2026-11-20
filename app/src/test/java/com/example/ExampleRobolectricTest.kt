package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.engine.VideoAudioMuxer
import com.example.data.local.AppDatabase
import com.example.data.model.DownloadItem
import com.example.data.model.DownloadStatus
import com.example.data.model.PlatformType
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ExampleRobolectricTest {

    @Test
    fun `read string from context`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val appName = context.getString(R.string.app_name)
        assertEquals("ClipDrop", appName)
    }

    @Test
    fun `platform detection works for supported services`() {
        assertEquals(
            PlatformType.YOUTUBE,
            PlatformType.fromUrl("https://www.youtube.com/watch?v=dQw4w9WgXcQ")
        )
        assertEquals(
            PlatformType.TIKTOK,
            PlatformType.fromUrl("https://www.tiktok.com/@creator/video/123456789")
        )
        assertEquals(
            PlatformType.INSTAGRAM,
            PlatformType.fromUrl("https://www.instagram.com/reel/C8xyz123/")
        )
        assertEquals(
            PlatformType.FACEBOOK,
            PlatformType.fromUrl("https://www.facebook.com/watch/?v=987654321")
        )
        assertTrue(
            PlatformType.isValidVideoUrl("https://youtu.be/dQw4w9WgXcQ")
        )
    }

    @Test
    fun `extractUrlFromText correctly extracts URL from surrounding social share text`() {
        val sharedFromTikTok = "Schau dir dieses coole Video an! https://vm.tiktok.com/ZM1234567/ viel Spaß"
        val extracted = PlatformType.extractUrlFromText(sharedFromTikTok)
        assertEquals("https://vm.tiktok.com/ZM1234567/", extracted)
        assertEquals(PlatformType.TIKTOK, PlatformType.fromUrl(extracted))

        val sharedFromInsta = "Check this out https://www.instagram.com/reel/C8xyz123/"
        val extractedInsta = PlatformType.extractUrlFromText(sharedFromInsta)
        assertEquals("https://www.instagram.com/reel/C8xyz123/", extractedInsta)
        assertEquals(PlatformType.INSTAGRAM, PlatformType.fromUrl(extractedInsta))
    }

    @Test
    fun `media validator rejects empty or fake HTML error files`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val fakeMp4 = File(context.cacheDir, "fake_error.mp4")
        fakeMp4.writeText("<html><body>Error 403 Forbidden</body></html>")
        assertFalse(VideoAudioMuxer.isValidMediaFile(fakeMp4, requireVideoTrack = true))

        val largeGarbage = File(context.cacheDir, "large_garbage.mp4")
        largeGarbage.writeBytes(ByteArray(32_768) { 0x41 })
        assertFalse(VideoAudioMuxer.isValidMediaFile(largeGarbage, requireVideoTrack = true))

        fakeMp4.delete()
        largeGarbage.delete()
    }

    @Test
    fun `mediathek dao excludes failed and zero byte downloads and cleans them up`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val dao = db.downloadDao()

        dao.insertDownload(
            DownloadItem(
                url = "https://www.youtube.com/watch?v=failed12345",
                title = "Broken YouTube Video",
                platform = PlatformType.YOUTUBE.name,
                status = DownloadStatus.FAILED.name,
                fileSizeBytes = 0L
            )
        )
        dao.insertDownload(
            DownloadItem(
                url = "https://www.youtube.com/watch?v=tiny1234567",
                title = "Tiny Fake Video",
                platform = PlatformType.YOUTUBE.name,
                status = DownloadStatus.COMPLETED.name,
                fileSizeBytes = 512L
            )
        )
        dao.insertDownload(
            DownloadItem(
                url = "https://www.tiktok.com/@user/video/123456",
                title = "Valid TikTok Video",
                platform = PlatformType.TIKTOK.name,
                status = DownloadStatus.COMPLETED.name,
                fileSizeBytes = 2_500_000L
            )
        )

        val visibleList = dao.getAllDownloadsList()
        assertEquals(1, visibleList.size)
        assertEquals("Valid TikTok Video", visibleList.first().title)

        dao.cleanupIncompleteDownloads()
        assertEquals(1, dao.getAllDownloadsList().size)

        db.close()
    }
}
