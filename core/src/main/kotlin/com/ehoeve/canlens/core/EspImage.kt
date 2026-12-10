package com.ehoeve.canlens.core

import java.security.MessageDigest

/**
 * A DashKit firmware file (an ESP32 app image, the app-only .bin): whether it can be installed, what it says it is, and
 * whether a running DashKit's "V" line says it is that build. The firmware is unsigned, so the sha256 sent with the
 * image is the only check that it arrived as it left.
 */
object EspImage {
    /** The DashKit's ota_0 and ota_1 partitions. */
    const val SLOT_BYTES = 0x200000
    private const val IMAGE_MAGIC = 0xE9
    /** esp_app_desc_t follows the 24-byte image header and the first segment's 8-byte header. */
    private const val DESC_AT = 32
    private const val DESC_MAGIC = 0xABCD5432.toInt()
    private const val DESC_BYTES = 144

    /** What esp_app_desc_t says: the build [date] and [time] are what the DashKit's "V" line repeats. */
    data class App(val project: String, val version: String, val date: String, val time: String) {
        val build: String get() = squeeze("$date $time")
    }

    /** Why [image] can't be installed, or null when it can. */
    fun problem(image: ByteArray): String? = when {
        image.isEmpty() -> "the file is empty"
        image.size > SLOT_BYTES -> "the file is bigger than the DashKit's firmware slot ($SLOT_BYTES bytes)"
        image[0].toInt() and 0xFF != IMAGE_MAGIC -> "that isn't a firmware image (.bin)"
        app(image) == null -> "the image has no app description (a merged or bootloader image? use the app-only .bin)"
        else -> null
    }

    fun app(image: ByteArray): App? {
        if (image.size < DESC_AT + DESC_BYTES || int(image, DESC_AT) != DESC_MAGIC) return null
        return App(text(image, 80, 32), text(image, 48, 32), text(image, 128, 16), text(image, 112, 16))
    }

    fun sha256(image: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(image))

    /**
     * Whether the DashKit's "V" line text is [app]'s build. The text is `<date> <time>`, perhaps followed by
     * `,<version>` or, since 2026-12-10, ` <short commit>` (`-dirty` possible). The date and time decide; when the
     * image's version is itself a commit (ESP-IDF's default, `git describe`) and the line names one, they must agree too.
     * The date comes from __DATE__, which pads a one-digit day with a space: spaces are squeezed.
     */
    fun sameBuild(v: String, app: App): Boolean {
        val said = squeeze(v.substringBefore(','))
        if (said != app.build && !said.startsWith(app.build + " ")) return false
        val commit = said.removePrefix(app.build).trim()
        return commit.isEmpty() || !COMMIT.matches(app.version) || !COMMIT.matches(commit) || commit == app.version
    }

    /** The commit a "V" line names after its date and time (since 2026-12-10), or null. */
    fun commitOf(v: String): String? = squeeze(v.substringBefore(',')).split(' ').getOrNull(4)?.takeIf { COMMIT.matches(it) }

    /** A short git commit as the firmware prints it: hex, perhaps `-dirty`. */
    private val COMMIT = Regex("[0-9a-f]{7,12}(-dirty)?")

    private val SPACES = Regex("\\s+")

    private fun squeeze(text: String) = text.trim().replace(SPACES, " ")

    private fun int(b: ByteArray, at: Int) =
        (b[at].toInt() and 0xFF) or (b[at + 1].toInt() and 0xFF shl 8) or (b[at + 2].toInt() and 0xFF shl 16) or (b[at + 3].toInt() shl 24)

    private fun text(b: ByteArray, at: Int, max: Int): String {
        var end = at
        while (end < at + max && b[end].toInt() != 0) end++
        return String(b, at, end - at, Charsets.US_ASCII).trim()
    }
}
