package mangautils.server

import okhttp3.OkHttpClient
import okhttp3.Request
import java.awt.Image
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO

/**
 * Perceptual cover matching (dHash). Downscales each cover to 9x8 grayscale and compares the
 * left-to-right gradient as a 64-bit fingerprint, so AniList's higher-resolution/sharper art still
 * matches a lower-quality local cover of the same image. A secondary confidence signal for the match
 * screen — not used for ranking or auto-link.
 */
object CoverHash {
    private val client = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS).readTimeout(10, TimeUnit.SECONDS).build()

    fun fetch(url: String): ByteArray? = runCatching {
        client.newCall(Request.Builder().url(url).header("User-Agent", "manga-utils/1.0").build()).execute().use {
            if (it.isSuccessful) it.body?.bytes() else null
        }
    }.getOrNull()

    /** 64-bit difference hash, or null if the bytes aren't a decodable image. */
    fun dhash(bytes: ByteArray): Long? = runCatching {
        val src = ImageIO.read(ByteArrayInputStream(bytes)) ?: return null
        val w = 9; val h = 8
        val small = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        val g = small.createGraphics()
        g.drawImage(src.getScaledInstance(w, h, Image.SCALE_SMOOTH), 0, 0, null)
        g.dispose()
        var hash = 0L; var bit = 0
        for (y in 0 until h) for (x in 0 until w - 1) {
            if (gray(small.getRGB(x, y)) > gray(small.getRGB(x + 1, y))) hash = hash or (1L shl bit)
            bit++
        }
        hash
    }.getOrNull()

    /** 0..100; 100 = identical fingerprints. */
    fun similarity(a: Long, b: Long): Int = (64 - java.lang.Long.bitCount(a xor b)) * 100 / 64

    private fun gray(rgb: Int): Int {
        val r = (rgb shr 16) and 0xff; val gr = (rgb shr 8) and 0xff; val b = rgb and 0xff
        return (r * 299 + gr * 587 + b * 114) / 1000
    }
}
