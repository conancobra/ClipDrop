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

    @Test
    fun `youtube googlevideo url gets matching client user agent`() {
        val iosUrl = "https://rr3---sn-4g5e6nsz.googlevideo.com/videoplayback?itag=18&c=IOS"
        val vrUrl = "https://rr3---sn-4g5e6nsz.googlevideo.com/videoplayback?itag=137&c=ANDROID_VR"
        val androidUrl = "https://rr3---sn-4g5e6nsz.googlevideo.com/videoplayback?itag=18&c=ANDROID"

        assertTrue(com.example.data.engine.YouTubeExtractorEngine.resolveUserAgentForUrl(iosUrl).contains("ios.youtube"))
        assertTrue(com.example.data.engine.YouTubeExtractorEngine.resolveUserAgentForUrl(vrUrl).contains("youtube.vr"))
        assertTrue(com.example.data.engine.YouTubeExtractorEngine.resolveUserAgentForUrl(androidUrl).contains("android.youtube"))
    }

    @Test
    fun `jump3r encodes valid pcm wav into real mp3 without javax sound`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val wavFile = File(context.cacheDir, "test_tone.wav")
        val mp3File = File(context.cacheDir, "test_tone.mp3")

        // Generate 0.5s of 44.1kHz mono 16-bit PCM silence/sine
        val sampleRate = 44100
        val numSamples = sampleRate / 2
        val pcmBytes = numSamples * 2
        val buf = java.nio.ByteBuffer.allocate(44 + pcmBytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        buf.put("RIFF".toByteArray())
        buf.putInt(36 + pcmBytes)
        buf.put("WAVE".toByteArray())
        buf.put("fmt ".toByteArray())
        buf.putInt(16)
        buf.putShort(1)
        buf.putShort(1)
        buf.putInt(sampleRate)
        buf.putInt(sampleRate * 2)
        buf.putShort(2)
        buf.putShort(16)
        buf.put("data".toByteArray())
        buf.putInt(pcmBytes)
        for (i in 0 until numSamples) {
            val sample = (kotlin.math.sin(2.0 * Math.PI * 440.0 * i / sampleRate) * 8000).toInt().toShort()
            buf.putShort(sample)
        }
        wavFile.writeBytes(buf.array())

        val exitCode = de.sciss.jump3r.Main().run(
            arrayOf("--silent", "-b", "128", wavFile.absolutePath, mp3File.absolutePath)
        )
        assertEquals(0, exitCode)
        assertTrue(mp3File.exists() && mp3File.length() > 1000L)

        wavFile.delete()
        mp3File.delete()
    }

    @Test
    fun `suno ai urls are detected and validated including bare and share text`() {
        val shareText = "Hör dir diesen KI-Song an: https://suno.com/s/AbCd1234EfGh! Mega!"
        val extracted = PlatformType.extractUrlFromText(shareText)
        assertEquals("https://suno.com/s/AbCd1234EfGh", extracted)
        assertEquals(PlatformType.SUNO, PlatformType.fromUrl(extracted))
        assertTrue(PlatformType.isValidVideoUrl(extracted))

        val bareText = "suno.com/song/12345678-1234-1234-1234-1234567890ab"
        val extractedBare = PlatformType.extractUrlFromText(bareText)
        assertEquals("https://suno.com/song/12345678-1234-1234-1234-1234567890ab", extractedBare)
        assertEquals(PlatformType.SUNO, PlatformType.fromUrl(extractedBare))
        assertTrue(PlatformType.isValidVideoUrl(extractedBare))
    }

    @Test
    fun `suno extractor validates audio signatures and rejects encrypted or html payloads`() {
        val extractor = com.example.data.engine.SunoExtractorService()

        // Valid MP3 ID3 header
        val mp3Header = ByteArray(64)
        "ID3".toByteArray().copyInto(mp3Header)
        assertTrue(extractor.hasValidAudioContainerSignature(mp3Header, mp3Header.size, "audio/mpeg", "https://cdn1.suno.ai/test.mp3"))
        assertEquals("mp3" to "audio/mpeg", extractor.detectAudioContainer(mp3Header, null, "https://cdn1.suno.ai/test.mp3"))

        // Valid MP4/M4A ftyp header
        val m4aHeader = ByteArray(64)
        "ftypisom".toByteArray().copyInto(m4aHeader, destinationOffset = 4)
        assertTrue(extractor.hasValidAudioContainerSignature(m4aHeader, m4aHeader.size, "audio/mp4", "https://d123.cloudfront.net/audio.m4a"))
        assertEquals("m4a" to "audio/mp4", extractor.detectAudioContainer(m4aHeader, null, "https://d123.cloudfront.net/audio.m4a"))

        // Encrypted/garbage m4a bytes without ftyp box should be rejected
        val encryptedM4a = ByteArray(64) { 0x55 }
        assertFalse(extractor.hasValidAudioContainerSignature(encryptedM4a, encryptedM4a.size, "audio/mp4", "https://d123.cloudfront.net/audio.m4a"))
    }
}
