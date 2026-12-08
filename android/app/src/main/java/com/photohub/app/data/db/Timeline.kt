package com.photohub.app.data.db

/**
 * The photo lists built in memory from the plain tables, instead of one big SQL query.
 *
 * Why: Android hands a query's rows over in 2 MB pieces and runs the query again from the start for
 * every next piece. The old query (a UNION over ~90,000 rows with a sort) therefore ran about 14
 * times per list - tens of seconds, sometimes minutes. Reading each table plainly costs little even
 * when it is re-run, and joining ~90,000 rows in hash maps takes a fraction of a second.
 * The rules are the same as the old SQL (see TIMELINE_SELECT in Db.kt).
 */
data class RemoteSlim(val hash: String, val fileHash: String, val kind: String, val mime: String?, val takenAt: Long, val tz: Int?,
                      val lat: Double?, val lon: Double?, val w: Int?, val h: Int?, val duration: Double?, val bytes: Long,
                      val name: String, val stores: String, val space: String, val place: String?, val rot: Int)

data class LocalSlim(val mediaStoreId: Long, val uri: String, val kind: String, val mime: String?, val name: String, val size: Long,
                     val takenAt: Long, val w: Int?, val h: Int?, val lat: Double?, val lon: Double?, val fileHash: String?,
                     val onNas: Boolean)

/** The four tables, read in one transaction (one consistent moment). */
data class TimelineParts(val remote: List<RemoteSlim>, val local: List<LocalSlim>, val drive: List<DriveFile>,
                         val aliases: List<RemoteAlias>)

object Timeline {
    private const val DAY = 86_400_000L

    /**
     * [spaces]: which Synology photos (mine / minefam for マイフォト; shared, family, minefam, granted for
     * ファミリー). [withPhoneAndDrive]: also this phone's own photos and the Drive copies that are nowhere else.
     */
    fun build(p: TimelineParts, spaces: Set<String>, withPhoneAndDrive: Boolean): List<TimelineItem> {
        val localByFile = HashMap<String, MutableList<LocalSlim>>()
        for (l in p.local) l.fileHash?.let { localByFile.getOrPut(it) { ArrayList(1) } += l }
        val driveByFile = p.drive.associateBy { it.fileHash }
        val remoteFiles = HashSet<String>(p.remote.size * 2).apply { p.remote.forEach { add(it.fileHash) } }
        val remoteHashes = HashSet<String>(p.remote.size * 2).apply { p.remote.forEach { add(it.hash) } }
        // other files that are the same photo as one on the Synology (e.g. the phone's original in Drive)
        val aliasesOf = HashMap<String, MutableList<String>>()          // remote hash -> other file hashes
        val aliasToRemote = HashMap<String, String>()                    // other file hash -> remote hash
        for (a in p.aliases) { aliasesOf.getOrPut(a.hash) { ArrayList(1) } += a.fileHash; aliasToRemote[a.fileHash] = a.hash }

        val out = ArrayList<TimelineItem>(p.remote.size + p.local.size / 4)
        for (r in p.remote) {
            if (r.space !in spaces) continue
            val locals = localByFile[r.fileHash]
            val d = driveByFile[r.fileHash]
            // a photo dated the day it reached the Synology (no date inside): the phone's / Drive's date is the real one
            val early = r.takenAt - DAY
            val takenAt = locals?.filter { it.takenAt < early }?.minOfOrNull { it.takenAt }
                ?: d?.takenAt?.takeIf { it in 1 until early }
                ?: r.takenAt
            var stores = r.stores
            if (locals != null) stores += ",phone"
            if (!r.stores.contains("drive") && (d != null || aliasesOf[r.hash]?.any { it in driveByFile } == true)) stores += ",drive"
            out += TimelineItem(r.hash, r.hash, locals?.firstOrNull()?.uri, r.kind, takenAt, r.tz, r.name, stores, r.lat, r.lon,
                r.bytes, r.w, r.h, r.duration, r.mime, d?.driveId, r.place, r.rot)
        }
        if (withPhoneAndDrive) {
            val localFiles = HashSet<String>()
            for (l in p.local) {
                val fh = l.fileHash
                if (fh != null) localFiles += fh
                // on the Synology already (itself, or the same photo with other bytes): shown once, as that one
                if (fh != null && (fh in remoteFiles || aliasToRemote[fh]?.let { it in remoteHashes } == true)) continue
                val d = fh?.let { driveByFile[it] }
                out += TimelineItem("local:${l.mediaStoreId}", null, l.uri, l.kind, l.takenAt, null, l.name,
                    "phone" + (if (l.onNas) ",nas" else "") + (if (d != null) ",drive" else ""), l.lat, l.lon, l.size, l.w, l.h,
                    null, l.mime, d?.driveId, null, 0)
            }
            // the same photo from Google Photos (Takeout) is on the Synology with other bytes: same name, same day
            val remoteByName = HashMap<String, MutableList<Long>>()
            for (r in p.remote) remoteByName.getOrPut(r.name) { ArrayList(1) } += r.takenAt
            for (d in p.drive) {
                val fh = d.fileHash
                if (fh in remoteFiles || aliasToRemote[fh]?.let { it in remoteHashes } == true || fh in localFiles) continue
                if (d.takenAt > 0 && remoteByName[d.name]?.any { kotlin.math.abs(it - d.takenAt) < 129_600_000L } == true) continue
                out += TimelineItem("drive:$fh", null, null, if (d.mime?.startsWith("video/") == true) "video" else "photo",
                    d.takenAt, null, d.name, "drive", null, null, d.size, null, null, null, d.mime, d.driveId, null, 0)
            }
        }
        out.sortByDescending { it.takenAt }
        return out
    }
}
