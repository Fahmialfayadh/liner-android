package com.hkamori.liner.android.storage

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.StatFs
import android.provider.OpenableColumns
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest

data class LocatedMediaFile(
    val file: File,
    val mimeType: String,
)

private fun sha1Key(value: String): String {
    val digest = MessageDigest.getInstance("SHA-1").digest(value.toByteArray(Charsets.UTF_8))
    return digest.joinToString("") { "%02x".format(it) }.take(20)
}

private fun baseMime(mime: String?): String {
    return (mime ?: "").substringBefore(";").trim().lowercase()
}

private fun audioExt(mime: String): String = when (baseMime(mime)) {
    "audio/webm", "video/webm" -> "webm"
    "audio/mp4", "video/mp4", "audio/m4a", "audio/x-m4a" -> "m4a"
    "audio/mpeg", "audio/mp3" -> "mp3"
    "audio/ogg" -> "ogg"
    "audio/opus" -> "opus"
    "audio/flac" -> "flac"
    "audio/wav", "audio/x-wav" -> "wav"
    "audio/aac" -> "aac"
    else -> "bin"
}

private fun imageExt(mime: String): String = when (baseMime(mime)) {
    "image/jpeg", "image/jpg" -> "jpg"
    "image/png" -> "png"
    "image/webp" -> "webp"
    "image/gif" -> "gif"
    else -> "jpg"
}

private fun mimeFromExt(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
    "webm" -> "audio/webm"
    "m4a" -> "audio/mp4"
    "mp3" -> "audio/mpeg"
    "ogg" -> "audio/ogg"
    "opus" -> "audio/opus"
    "flac" -> "audio/flac"
    "wav" -> "audio/wav"
    "aac" -> "audio/aac"
    "jpg", "jpeg" -> "image/jpeg"
    "png" -> "image/png"
    "webp" -> "image/webp"
    "gif" -> "image/gif"
    else -> "application/octet-stream"
}

private fun writeAtomic(target: File, bytes: ByteArray) {
    target.parentFile?.mkdirs()
    val tmp = File(target.parentFile, "${target.name}.tmp")
    FileOutputStream(tmp).use { it.write(bytes) }
    if (!tmp.renameTo(target)) {
        target.writeBytes(bytes)
        tmp.delete()
    }
}

private fun folderBytes(dir: File): Long {
    if (!dir.exists() || !dir.isDirectory) return 0L
    var total = 0L
    dir.listFiles()?.forEach { f ->
        if (f.isFile) total += f.length()
    }
    return total
}

private val KEY_REGEX = Regex("^[a-f0-9]{20}$")

class AudioCacheStore(private val root: File) {
    private val indexFile = File(root, "index.json")

    @Synchronized
    private fun loadIndex(): JSONObject {
        return try {
            if (indexFile.exists()) JSONObject(indexFile.readText()) else JSONObject()
        } catch (_: Throwable) {
            JSONObject()
        }
    }

    @Synchronized
    private fun saveIndex(obj: JSONObject) {
        writeAtomic(indexFile, obj.toString().toByteArray(Charsets.UTF_8))
    }

    @Synchronized
    fun put(trackId: String, bytes: ByteArray, mimeType: String): Triple<String, Long, Boolean> {
        if (bytes.isEmpty()) return Triple("", 0L, false)
        root.mkdirs()
        val key = sha1Key(trackId)
        val ext = audioExt(mimeType)
        val fileName = "$key.$ext"
        val file = File(root, fileName)
        writeAtomic(file, bytes)

        val idx = loadIndex()
        // Remove previous file for same key if extension changed
        idx.optJSONObject(key)?.optString("file")?.takeIf { it.isNotEmpty() && it != fileName }?.let {
            File(root, it).delete()
        }
        val entry = JSONObject()
            .put("trackId", trackId)
            .put("file", fileName)
            .put("mimeType", baseMime(mimeType).ifEmpty { mimeFromExt(fileName) })
            .put("byteSize", bytes.size.toLong())
        idx.put(key, entry)
        saveIndex(idx)
        return Triple(key, bytes.size.toLong(), true)
    }

    @Synchronized
    fun has(trackId: String): Triple<Boolean, Long, String> {
        val key = sha1Key(trackId)
        val entry = loadIndex().optJSONObject(key) ?: return Triple(false, 0L, key)
        val fileName = entry.optString("file")
        val file = File(root, fileName)
        return if (fileName.isNotEmpty() && file.exists() && file.length() > 0) {
            Triple(true, file.length(), key)
        } else {
            Triple(false, 0L, key)
        }
    }

    @Synchronized
    fun locate(key: String): LocatedMediaFile? {
        if (!KEY_REGEX.matches(key)) return null
        val entry = loadIndex().optJSONObject(key) ?: return null
        val fileName = entry.optString("file")
        val file = File(root, fileName)
        if (!file.exists()) return null
        val mime = entry.optString("mimeType").ifEmpty { mimeFromExt(fileName) }
        return LocatedMediaFile(file, mime)
    }

    @Synchronized
    fun delete(trackId: String): Boolean {
        val key = sha1Key(trackId)
        val idx = loadIndex()
        val entry = idx.optJSONObject(key) ?: return false
        val fileName = entry.optString("file")
        if (fileName.isNotEmpty()) File(root, fileName).delete()
        idx.remove(key)
        saveIndex(idx)
        return true
    }

    @Synchronized
    fun clear(): Boolean {
        if (root.exists()) {
            root.listFiles()?.forEach { it.delete() }
        }
        return true
    }

    @Synchronized
    fun stats(): Pair<Long, Int> {
        val idx = loadIndex()
        var bytes = 0L
        var count = 0
        val keys = idx.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val fileName = idx.optJSONObject(k)?.optString("file") ?: continue
            val f = File(root, fileName)
            if (f.exists()) {
                bytes += f.length()
                count++
            }
        }
        return Pair(bytes, count)
    }

    fun getPath(): String = root.absolutePath
}

class SavedTrackStore(private val root: File) {
    private val indexFile = File(root, "library.json")
    private val audioDir = File(root, "audio")
    private val coversDir = File(root, "covers")
    private val lyricsDir = File(root, "lyrics")

    @Synchronized
    private fun loadRecords(): JSONArray {
        return try {
            if (indexFile.exists()) JSONArray(indexFile.readText()) else JSONArray()
        } catch (_: Throwable) {
            JSONArray()
        }
    }

    @Synchronized
    private fun saveRecords(arr: JSONArray) {
        writeAtomic(indexFile, arr.toString().toByteArray(Charsets.UTF_8))
    }

    @Synchronized
    fun listJson(): String = loadRecords().toString()

    @Synchronized
    fun save(
        meta: JSONObject,
        audioBytes: ByteArray,
        mimeType: String,
        coverBytes: ByteArray?,
        coverMimeType: String?,
        lyricsState: String?,
        lyricsJson: String?,
    ): String {
        val trackId = meta.optString("trackId")
        if (trackId.isEmpty() || audioBytes.isEmpty()) return "null"
        val key = sha1Key(trackId)
        val audioFileName = "$key.${audioExt(mimeType)}"
        writeAtomic(File(audioDir, audioFileName), audioBytes)

        var coverFileName: String? = null
        if (coverBytes != null && coverBytes.isNotEmpty()) {
            coverFileName = "$key.${imageExt(coverMimeType ?: "image/jpeg")}"
            writeAtomic(File(coversDir, coverFileName), coverBytes)
        }

        if (!lyricsState.isNullOrEmpty()) {
            val payload = JSONObject().put("state", lyricsState)
            if (lyricsJson != null) payload.put("lyrics", JSONObject(lyricsJson))
            writeAtomic(File(lyricsDir, "$key.json"), payload.toString().toByteArray(Charsets.UTF_8))
        }

        val record = JSONObject(meta.toString())
            .put("key", key)
            .put("audioFile", audioFileName)
            .put("mimeType", baseMime(mimeType).ifEmpty { mimeFromExt(audioFileName) })
            .put("byteSize", audioBytes.size.toLong())
            .put("savedAt", System.currentTimeMillis())
        if (coverFileName != null) record.put("coverFile", coverFileName)
        if (!lyricsState.isNullOrEmpty()) record.put("lyrics", lyricsState)

        val records = loadRecords()
        val next = JSONArray()
        for (i in 0 until records.length()) {
            val existing = records.optJSONObject(i) ?: continue
            if (existing.optString("trackId") != trackId) next.put(existing)
        }
        next.put(record)
        saveRecords(next)
        return record.toString()
    }

    @Synchronized
    fun locate(kind: String, key: String): LocatedMediaFile? {
        if (!KEY_REGEX.matches(key)) return null
        val records = loadRecords()
        for (i in 0 until records.length()) {
            val rec = records.optJSONObject(i) ?: continue
            if (rec.optString("key") != key) continue
            return when (kind) {
                "audio" -> {
                    val f = File(audioDir, rec.optString("audioFile"))
                    if (f.exists()) LocatedMediaFile(f, rec.optString("mimeType").ifEmpty { mimeFromExt(f.name) }) else null
                }
                "cover" -> {
                    val cf = rec.optString("coverFile")
                    if (cf.isEmpty()) return null
                    val f = File(coversDir, cf)
                    if (f.exists()) LocatedMediaFile(f, mimeFromExt(f.name)) else null
                }
                else -> null
            }
        }
        return null
    }

    @Synchronized
    fun remove(trackIds: List<String>): Int {
        val drop = trackIds.toSet()
        val records = loadRecords()
        val next = JSONArray()
        var removed = 0
        for (i in 0 until records.length()) {
            val rec = records.optJSONObject(i) ?: continue
            if (rec.optString("trackId") in drop) {
                File(audioDir, rec.optString("audioFile")).delete()
                val cf = rec.optString("coverFile")
                if (cf.isNotEmpty()) File(coversDir, cf).delete()
                File(lyricsDir, "${rec.optString("key")}.json").delete()
                removed++
            } else {
                next.put(rec)
            }
        }
        saveRecords(next)
        return removed
    }

    @Synchronized
    fun removeAll(): Int {
        val count = loadRecords().length()
        listOf(audioDir, coversDir, lyricsDir).forEach { dir ->
            dir.listFiles()?.forEach { it.delete() }
        }
        saveRecords(JSONArray())
        return count
    }

    @Synchronized
    fun usage(): Triple<Int, Long, Long?> {
        val count = loadRecords().length()
        val bytes = folderBytes(audioDir) + folderBytes(coversDir) + folderBytes(lyricsDir)
        val freeBytes = try {
            root.mkdirs()
            val stat = StatFs(root.absolutePath)
            stat.availableBytes
        } catch (_: Throwable) {
            null
        }
        return Triple(count, bytes, freeBytes)
    }

    @Synchronized
    fun usageOf(trackIds: List<String>): Pair<Int, Long> {
        val wanted = trackIds.toSet()
        val records = loadRecords()
        var count = 0
        var bytes = 0L
        for (i in 0 until records.length()) {
            val rec = records.optJSONObject(i) ?: continue
            if (rec.optString("trackId") in wanted) {
                count++
                bytes += File(audioDir, rec.optString("audioFile")).let { if (it.exists()) it.length() else 0L }
                val cf = rec.optString("coverFile")
                if (cf.isNotEmpty()) bytes += File(coversDir, cf).let { if (it.exists()) it.length() else 0L }
                bytes += File(lyricsDir, "${rec.optString("key")}.json").let { if (it.exists()) it.length() else 0L }
            }
        }
        return Pair(count, bytes)
    }

    @Synchronized
    fun getLyricsJson(trackId: String): String? {
        val key = sha1Key(trackId)
        val f = File(lyricsDir, "$key.json")
        if (!f.exists()) return null
        return try {
            val obj = JSONObject(f.readText())
            if (obj.has("lyrics")) obj.get("lyrics").toString() else null
        } catch (_: Throwable) {
            null
        }
    }

    @Synchronized
    fun setLyrics(trackId: String, state: String, lyricsJson: String?): Boolean {
        val key = sha1Key(trackId)
        val records = loadRecords()
        var found = false
        for (i in 0 until records.length()) {
            val rec = records.optJSONObject(i) ?: continue
            if (rec.optString("trackId") == trackId) {
                rec.put("lyrics", state)
                found = true
            }
        }
        if (!found) return false
        val payload = JSONObject().put("state", state)
        if (lyricsJson != null) {
            try {
                payload.put("lyrics", JSONObject(lyricsJson))
            } catch (_: Throwable) {
                payload.put("lyrics", JSONArray(lyricsJson))
            }
        }
        writeAtomic(File(lyricsDir, "$key.json"), payload.toString().toByteArray(Charsets.UTF_8))
        saveRecords(records)
        return true
    }
}

class LocalTrackStore(private val root: File) {
    private val indexFile = File(root, "library.json")
    private val audioDir = File(root, "audio")
    private val coversDir = File(root, "covers")

    @Synchronized
    private fun loadRecords(): JSONArray {
        return try {
            if (indexFile.exists()) JSONArray(indexFile.readText()) else JSONArray()
        } catch (_: Throwable) {
            JSONArray()
        }
    }

    @Synchronized
    private fun saveRecords(arr: JSONArray) {
        writeAtomic(indexFile, arr.toString().toByteArray(Charsets.UTF_8))
    }

    @Synchronized
    fun listJson(): String = loadRecords().toString()

    @Synchronized
    fun importUris(context: Context, uris: List<Uri>): String {
        val records = loadRecords()
        val existingIds = mutableSetOf<String>()
        for (i in 0 until records.length()) {
            records.optJSONObject(i)?.optString("id")?.let { existingIds.add(it) }
        }
        val added = JSONArray()
        val failed = JSONArray()
        var duplicates = 0

        for (uri in uris) {
            try {
                val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                if (bytes == null) {
                    failed.put(uri.toString())
                    continue
                }
                val hash = MessageDigest.getInstance("SHA-1").digest(bytes)
                    .joinToString("") { "%02x".format(it) }.take(20)
                if (hash in existingIds) {
                    duplicates++
                    continue
                }
                val mime = context.contentResolver.getType(uri) ?: "audio/mpeg"
                val fileName = queryDisplayName(context, uri) ?: "$hash.${audioExt(mime)}"
                val audioFileName = "$hash.${audioExt(mime)}"
                writeAtomic(File(audioDir, audioFileName), bytes)

                var title = fileName.substringBeforeLast('.')
                var artist = "Unknown Artist"
                var album = ""
                var durationMs = 0L
                var coverFileName: String? = null

                val retriever = MediaMetadataRetriever()
                try {
                    retriever.setDataSource(context, uri)
                    retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
                        ?.takeIf { it.isNotBlank() }?.let { title = it }
                    retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
                        ?.takeIf { it.isNotBlank() }?.let { artist = it }
                    retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM)
                        ?.takeIf { it.isNotBlank() }?.let { album = it }
                    retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                        ?.toLongOrNull()?.let { durationMs = it }
                    retriever.embeddedPicture?.takeIf { it.isNotEmpty() }?.let { pic ->
                        coverFileName = "$hash.jpg"
                        writeAtomic(File(coversDir, coverFileName!!), pic)
                    }
                } catch (_: Throwable) {
                } finally {
                    try {
                        retriever.release()
                    } catch (_: Throwable) {
                    }
                }

                val rec = JSONObject()
                    .put("id", hash)
                    .put("title", title)
                    .put("artist", artist)
                    .put("durationMs", durationMs)
                    .put("fileName", fileName)
                    .put("audioFile", audioFileName)
                    .put("mimeType", baseMime(mime).ifEmpty { mimeFromExt(audioFileName) })
                    .put("byteSize", bytes.size.toLong())
                    .put("addedAt", System.currentTimeMillis())
                if (album.isNotEmpty()) rec.put("album", album)
                if (coverFileName != null) rec.put("coverFile", coverFileName)

                records.put(rec)
                added.put(rec)
                existingIds.add(hash)
            } catch (_: Throwable) {
                failed.put(uri.toString())
            }
        }

        saveRecords(records)
        return JSONObject()
            .put("added", added)
            .put("duplicates", duplicates)
            .put("failed", failed)
            .toString()
    }

    private fun queryDisplayName(context: Context, uri: Uri): String? {
        return try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                }
        } catch (_: Throwable) {
            null
        }
    }

    @Synchronized
    fun locate(kind: String, id: String): LocatedMediaFile? {
        if (!KEY_REGEX.matches(id)) return null
        val records = loadRecords()
        for (i in 0 until records.length()) {
            val rec = records.optJSONObject(i) ?: continue
            if (rec.optString("id") != id) continue
            return when (kind) {
                "audio" -> {
                    val f = File(audioDir, rec.optString("audioFile"))
                    if (f.exists()) LocatedMediaFile(f, rec.optString("mimeType").ifEmpty { mimeFromExt(f.name) }) else null
                }
                "cover" -> {
                    val cf = rec.optString("coverFile")
                    if (cf.isEmpty()) return null
                    val f = File(coversDir, cf)
                    if (f.exists()) LocatedMediaFile(f, mimeFromExt(f.name)) else null
                }
                else -> null
            }
        }
        return null
    }

    @Synchronized
    fun remove(ids: List<String>) {
        val drop = ids.toSet()
        val records = loadRecords()
        val next = JSONArray()
        for (i in 0 until records.length()) {
            val rec = records.optJSONObject(i) ?: continue
            if (rec.optString("id") in drop) {
                File(audioDir, rec.optString("audioFile")).delete()
                val cf = rec.optString("coverFile")
                if (cf.isNotEmpty()) File(coversDir, cf).delete()
            } else {
                next.put(rec)
            }
        }
        saveRecords(next)
    }

    @Synchronized
    fun removeAll(): Int {
        val count = loadRecords().length()
        audioDir.listFiles()?.forEach { it.delete() }
        coversDir.listFiles()?.forEach { it.delete() }
        saveRecords(JSONArray())
        return count
    }

    @Synchronized
    fun usage(): Pair<Int, Long> {
        return Pair(loadRecords().length(), folderBytes(audioDir) + folderBytes(coversDir))
    }
}

object LinerMediaStores {
    @Volatile private var audioCache: AudioCacheStore? = null
    @Volatile private var savedTracks: SavedTrackStore? = null
    @Volatile private var localTracks: LocalTrackStore? = null

    fun init(context: Context) {
        if (audioCache != null) return
        synchronized(this) {
            if (audioCache == null) {
                val base = context.applicationContext.filesDir
                audioCache = AudioCacheStore(File(base, "audio-cache"))
                savedTracks = SavedTrackStore(File(base, "saved-tracks"))
                localTracks = LocalTrackStore(File(base, "local-tracks"))
            }
        }
    }

    fun audioCache(context: Context): AudioCacheStore {
        init(context)
        return audioCache!!
    }

    fun savedTracks(context: Context): SavedTrackStore {
        init(context)
        return savedTracks!!
    }

    fun localTracks(context: Context): LocalTrackStore {
        init(context)
        return localTracks!!
    }

    fun locateByUrl(context: Context, bucket: String, id: String): LocatedMediaFile? {
        val cleanId = id.trimStart('/')
        return when (bucket) {
            "audio" -> localTracks(context).locate("audio", cleanId)
            "cover" -> localTracks(context).locate("cover", cleanId)
            "saved-audio" -> savedTracks(context).locate("audio", cleanId)
            "saved-cover" -> savedTracks(context).locate("cover", cleanId)
            "cache-audio" -> audioCache(context).locate(cleanId)
            else -> null
        }
    }
}
