package com.example.myapplication.tracking

import android.util.AtomicFile
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import org.json.JSONArray
import org.json.JSONObject

data class StoredJourneys(val journeys: List<Journey>, val active: Journey?)

object JourneyCodec {
    private fun encode(journey: Journey) =
        JSONObject().apply {
            put("id", journey.id)
            put("startedAt", journey.startedAt)
            put("durationMillis", journey.durationMillis)
            put("distanceMeters", journey.distanceMeters)
            put("maxSpeed", journey.maxSpeed)
            put("interrupted", journey.interrupted)
            put("name", journey.name)
            put("notes", journey.notes)
            put("tags", JSONArray(journey.tags))
            put(
                "samples",
                JSONArray().apply {
                    journey.samples.forEach {
                        put(
                            JSONArray()
                                .put(it.recordedMillis)
                                .put(it.metersPerSecond)
                                .put(it.segment)
                        )
                    }
                },
            )
            put(
                "points",
                JSONArray().apply {
                    journey.points.forEach { p ->
                        put(
                            JSONArray()
                                .put(p.latitude)
                                .put(p.longitude)
                                .put(p.wallMillis)
                                .put(p.segment)
                        )
                    }
                },
            )
        }

    private fun decode(json: JSONObject): Journey {
        val points = json.getJSONArray("points")
        require(points.length() <= 6000) { "Too many route points" }
        val samples = if (json.has("samples")) json.getJSONArray("samples") else null
        require((samples?.length() ?: 0) <= 12000) { "Too many speed samples" }
        return Journey(
                json.getString("id"),
                json.getLong("startedAt"),
                json.getLong("durationMillis"),
                json.getDouble("distanceMeters"),
                json.getDouble("maxSpeed"),
                (0 until points.length()).map { i ->
                    val p = points.getJSONArray(i)
                    RoutePoint(p.getDouble(0), p.getDouble(1), p.getLong(2), p.getInt(3))
                },
                json.optBoolean("interrupted"),
                json.optString("name", ""),
                json.optString("notes", ""),
                samples?.let { samples ->
                    (0 until samples.length()).map { index ->
                        val s = samples.getJSONArray(index)
                        SpeedSample(s.getLong(0), s.getDouble(1), s.getInt(2))
                    }
                } ?: emptyList(),
                if (json.has("tags"))
                    json.getJSONArray("tags").let { tags ->
                        require(tags.length() <= 5) { "Too many journey tags" }
                        (0 until tags.length()).map { tags.getString(it) }
                    }
                else emptyList(),
            )
            .also(JourneyValidation::validate)
    }

    fun encodeAll(journeys: List<Journey>, active: Journey?): String =
        JSONObject()
            .apply {
                put("schema", 1)
                put("journeys", JSONArray().apply { journeys.forEach { put(encode(it)) } })
                if (active != null) put("active", encode(active))
            }
            .toString()

    fun decodeAll(text: String): StoredJourneys {
        val root = JSONObject(text)
        require(root.getInt("schema") == 1) { "Unsupported journey file" }
        val list = root.getJSONArray("journeys")
        val active =
            if (root.has("active") && !root.isNull("active")) root.getJSONObject("active") else null
        return StoredJourneys(
            (0 until list.length()).map { decode(list.getJSONObject(it)) },
            active?.let { decode(it) },
        )
    }

    fun gpx(journey: Journey): String {
        val date =
            SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
        return buildString {
            append(
                "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<gpx version=\"1.1\" creator=\"Velocity\" xmlns=\"http://www.topografix.com/GPX/1/1\"><trk><name>${xml(journey.name.ifBlank { "Velocity journey" })}</name><desc>${xml(journey.notes)}</desc>"
            )
            var segment: Int? = null
            if (journey.tags.isNotEmpty())
                append("<type>${xml(journey.tags.joinToString(", "))}</type>")
            journey.points.forEach { p ->
                if (segment != p.segment) {
                    if (segment != null) append("</trkseg>")
                    append("<trkseg>")
                    segment = p.segment
                }
                append(
                    "<trkpt lat=\"${p.latitude}\" lon=\"${p.longitude}\"><time>${date.format(Date(p.wallMillis))}</time></trkpt>"
                )
            }
            if (segment != null) append("</trkseg>")
            append("</trk></gpx>")
        }
    }

    private fun xml(value: String) =
        value
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&apos;")
}

/**
 * Saved history lives in journeys.json; the in-progress trip checkpoint lives in active.json, so
 * the ten-second checkpoint does not rewrite the whole history. Older files that keep the
 * checkpoint inside journeys.json are still read.
 */
class JourneyStorage(private val directory: File) {
    private val file = AtomicFile(File(directory, "journeys.json"))
    private val checkpoint = AtomicFile(File(directory, "active.json"))
    // Only touched by the single serialized save worker.
    private var writtenHistory: List<Journey>? = null

    fun load(): StoredJourneys {
        val history = read(file, "journeys.json") ?: StoredJourneys(emptyList(), null)
        val active = read(checkpoint, "active.json")?.active ?: history.active
        writtenHistory = null
        // A finished trip is written to history before its checkpoint is removed. If the app
        // stopped in between, the saved (named, tagged) journey wins over the stale checkpoint.
        return StoredJourneys(
            history.journeys,
            active?.takeIf { draft -> history.journeys.none { it.id == draft.id } },
        )
    }

    private fun read(target: AtomicFile, name: String): StoredJourneys? =
        try {
            target.openRead().bufferedReader().use { JourneyCodec.decodeAll(it.readText()) }
        } catch (missing: java.io.FileNotFoundException) {
            // An unreadable existing file (or invalid parent) is not an empty history.
            if (
                target.baseFile.exists() ||
                    File(directory, "$name.bak").exists() ||
                    (directory.exists() &&
                        (!directory.isDirectory || !directory.canRead() || !directory.canExecute()))
            ) {
                throw missing
            }
            null
        }

    fun save(journeys: List<Journey>, active: Journey?) {
        journeys.forEach(JourneyValidation::validate)
        active?.let(JourneyValidation::validate)
        // History lists are immutable and replaced on every change, so identity means unchanged.
        if (journeys !== writtenHistory || !file.baseFile.exists()) {
            write(file, JourneyCodec.encodeAll(journeys, null))
            writtenHistory = journeys
        }
        if (active != null) write(checkpoint, JourneyCodec.encodeAll(emptyList(), active))
        else if (checkpoint.baseFile.exists() || File(directory, "active.json.bak").exists())
            checkpoint.delete()
    }

    private fun write(target: AtomicFile, text: String) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        val output = target.startWrite()
        try {
            output.write(bytes)
            target.finishWrite(output)
        } catch (error: Exception) {
            target.failWrite(output)
            throw error
        }
    }
}
