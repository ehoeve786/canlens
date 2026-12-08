package com.ehoeve.canlens.core

/**
 * Paths an assistant may pass to the local API to open a log: only under Download/CANLens, no `..`, no absolute
 * path outside that tree. [normalize] returns the path relative to Download/CANLens (no leading slash).
 */
object ApiLogPath {
    const val ROOT = "Download/CANLens"

    private val ABSOLUTE_PREFIXES = listOf(
        "/sdcard/Download/CANLens/",
        "/storage/emulated/0/Download/CANLens/",
        "/mnt/sdcard/Download/CANLens/",
        "file:///sdcard/Download/CANLens/",
        "file:///storage/emulated/0/Download/CANLens/",
    )

    /**
     * The relative path under Download/CANLens, or an error saying why [raw] is refused.
     * Accepts `comma/…`, `Download/CANLens/comma/…`, and absolute `/sdcard/Download/CANLens/…` forms.
     */
    fun normalize(raw: String): String {
        var path = raw.trim().replace('\\', '/')
        if (path.isEmpty()) throw IllegalArgumentException("path is empty")
        if ('\u0000' in path) throw IllegalArgumentException("path must not hold a NUL byte")
        for (prefix in ABSOLUTE_PREFIXES) {
            if (path.startsWith(prefix, ignoreCase = true)) {
                path = path.substring(prefix.length)
                break
            }
        }
        if (path.startsWith("/")) throw IllegalArgumentException("path must stay under Download/CANLens")
        if (path.startsWith("$ROOT/", ignoreCase = true)) path = path.substring(ROOT.length + 1)
        else if (path.equals(ROOT, ignoreCase = true)) path = ""
        path = path.trimStart('/')
        val parts = path.split('/').filter { it.isNotEmpty() }
        if (parts.any { it == "." || it == ".." }) throw IllegalArgumentException("path must not hold . or ..")
        return parts.joinToString("/")
    }

    /** MediaStore [RELATIVE_PATH] (with trailing slash) and [DISPLAY_NAME] for a file relative path. */
    fun mediaStoreLocation(relativeFile: String): Pair<String, String> {
        val normalized = normalize(relativeFile)
        val slash = normalized.lastIndexOf('/')
        if (slash < 0) return "$ROOT/" to normalized
        val folder = normalized.substring(0, slash + 1)
        val name = normalized.substring(slash + 1)
        if (name.isEmpty()) throw IllegalArgumentException("path ends in a folder; pass a file, or open the folder with path=")
        return "$ROOT/$folder" to name
    }

    /** Whether [name] looks like a CAN log the app can read (candump, rlog, ASC, CSV, compressed). */
    fun isLogName(name: String): Boolean {
        val n = name.lowercase()
        if (n.startsWith("api-token")) return false
        // a recording's device logs (comma-log-*, dashkit-log-*) are text from the devices, not frames
        if (n.startsWith("comma-log-") || n.startsWith("dashkit-log-")) return false
        if (n.endsWith(".dbc") || n.endsWith(".txt") || n.endsWith(".json")) return false
        return n.endsWith(".log.zst") || n.endsWith(".log.bz2") || n.endsWith(".log.gz") ||
            n.endsWith(".log") || n.endsWith(".rlog") || n.endsWith(".rlog.zst") || n.endsWith(".rlog.bz2") ||
            n.endsWith(".zst") || n.endsWith(".bz2") || n.endsWith(".gz") ||
            n.endsWith(".asc") || n.endsWith(".csv")
    }

    /** Skips the app's own DBC copies and history when listing. */
    fun isListedRelative(relative: String): Boolean {
        val n = relative.lowercase()
        if (n.startsWith("dbc/") || n == "dbc") return false
        val name = relative.substringAfterLast('/')
        return isLogName(name)
    }
}
