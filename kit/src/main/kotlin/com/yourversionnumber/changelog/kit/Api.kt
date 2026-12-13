package com.yourversionnumber.changelog.kit

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.JsonNamingStrategy
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.serializer
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.ProtocolException
import java.net.URI
import java.net.URLEncoder
import java.util.UUID

class SessionEnded : kotlinx.coroutines.CancellationException()

/** What went wrong with a request, sorted by what the app should do next. */
class ApiException(
    /** The HTTP status, or 0 when no answer came (offline, timed out). */
    val status: Int,
    /** The API's stable code, or `network` and `unreadable` with no API answer. */
    val code: String,
    override val message: String,
    val field: String? = null,
    /** The note's current revision, with `revision_mismatch`. */
    val revision: String? = null,
    val retryAfterSeconds: Long? = null,
    /** How many check-ins a remembered place holds now, with deleting them's `revision_mismatch` (API 1.20.0). */
    val count: Int? = null,
) : Exception(message) {
    /** The token no longer works: stop sending, keep the queue, ask for a new one. */
    val signedOut: Boolean get() = status == 401

    /** Worth sending again later with the same idempotency key. */
    val retryable: Boolean get() = status == 0 || status == 429 || status >= 500 || code == "busy"
}

/**
 * A client of `/v1`. It holds the token only in memory; the app keeps it in
 * the Keystore. The token is never logged or put in a URL.
 */
class Api(
    val baseUrl: String,
    private val token: String,
    val userAgent: String,
    val current: () -> Boolean = { true },
) {
    // Recheck on the caller's dispatcher, on success and failure. A late
    // 401 belongs to the old session just as much as a successful read.
    private suspend fun <T> request(block: suspend () -> T): T {
        if (!current()) throw SessionEnded()
        try {
            return withContext(Dispatchers.IO) {
                if (!current()) throw SessionEnded()
                block()
            }
        } finally {
            if (!current()) throw SessionEnded()
        }
    }

    suspend fun me(): Me = send("GET", "v1/me")

    suspend fun createNote(note: NoteRequest, idempotencyKey: String): NoteReceipt =
        send("POST", "v1/notes", query = listOf("durable" to "true"), body = encode(note.copy(text = note.text?.wellFormed())), idempotencyKey = idempotencyKey)

    suspend fun note(date: String, id: String): NoteDetail = send("GET", "v1/notes/$date/$id")

    /**
     * The notes on those days (account days, `to` defaults to `from`; at most
     * 31 a request), oldest first. This token's own; every channel's with
     * `notes:all`, unless `mine`.
     */
    suspend fun notes(from: String, to: String = from, after: String? = null, mine: Boolean = false, limit: Int = 50): NoteList {
        val query = buildList {
            add("from" to from)
            if (to != from) add("to" to to)
            add("limit" to limit.toString())
            after?.let { add("after" to it) }
            if (mine) add("mine" to "true")
        }
        return send("GET", "v1/notes", query = query)
    }

    /** The timeline, newest first (API 1.15.0, `notes:read` or `notes:all`). `before` is the last page's `next`. */
    suspend fun days(before: String? = null, limit: Int = 30): DayList {
        val query = buildList {
            add("limit" to limit.toString())
            before?.let { add("before" to it) }
        }
        return send("GET", "v1/days", query = query)
    }

    /** One day with its first notes (API 1.15.0, `notes:read` or `notes:all`); the rest come from [notes] after `next`. */
    suspend fun day(date: String): DayDetail = send("GET", "v1/days/$date")

    /**
     * Notes with every word of `q` in their words, places, link names,
     * transcripts or descriptions, or with `tag`; newest first (API 1.15.0,
     * `notes:read` or `notes:all`). `after` is the last page's `next`.
     */
    suspend fun search(
        q: String? = null,
        tag: String? = null,
        from: String? = null,
        to: String? = null,
        after: String? = null,
        limit: Int = 50,
    ): SearchResults {
        val query = buildList {
            q?.takeIf { it.isNotBlank() }?.let { add("q" to it.trim()) }
            tag?.takeIf { it.isNotBlank() }?.let { add("tag" to it.removePrefix("#")) }
            from?.let { add("from" to it) }
            to?.let { add("to" to it) }
            after?.let { add("after" to it) }
            add("limit" to limit.toString())
        }
        return send("GET", "v1/search", query = query)
    }

    /** The same day of each earlier release, newest first, as the email's On this day (API 1.15.0). */
    suspend fun onThisDay(date: String? = null, before: String? = null, limit: Int = 10): OnThisDay {
        val query = buildList {
            date?.let { add("date" to it) }
            before?.let { add("before" to it) }
            add("limit" to limit.toString())
        }
        return send("GET", "v1/on-this-day", query = query)
    }

    /**
     * The places the account stopped, newest first (API 1.18.0, the `activity` scope), or only those with a tag, by
     * any spelling (1.21.0). `before` is the last page's `next`.
     */
    suspend fun checkIns(before: String? = null, tag: String? = null, limit: Int = 100): CheckInPage {
        val query = buildList {
            add("limit" to limit.toString())
            before?.let { add("before" to it) }
            tag?.let { add("tag" to it) }
        }
        return send("GET", "v1/check-ins", query = query)
    }

    /**
     * Every stay with a tag, newest first, a page at a time to the last, as the web's tag page lists them all (from
     * Codex's review of Changelog for iPhone #57: one page of 100 left the rest out of the page and its count). A
     * cursor that comes round again ends it.
     */
    suspend fun checkInsTagged(tag: String): List<CheckIn> {
        val stays = mutableListOf<CheckIn>()
        everyPage({ checkIns(before = it, tag = tag) }, { it.next }) { stays += it.items }
        return stays
    }

    /**
     * Sends a stop, or the end of one (API 1.18.0, `notes:write`). Through the Outbox, under its key. `kept` false
     * (1.20.0): it was at an ignored place and nothing was stored.
     */
    suspend fun addCheckIn(report: CheckInReport, idempotencyKey: String): CheckInWritten =
        send("POST", "v1/check-ins", body = encode(report), idempotencyKey = idempotencyKey)

    /** The places the account remembers (API 1.18.0, `activity`), each saying whether it's ignored (1.20.0). */
    suspend fun rememberedPlaces(): List<RememberedPlace> = send<RememberedPlaces>("GET", "v1/check-ins/places").places

    /** One remembered place, with `checkIns`: how many stays are at it, hidden ones too (API 1.20.0, `activity`). */
    suspend fun rememberedPlace(id: String): RememberedPlace = send<RememberedPlaceAnswer>("GET", "v1/check-ins/places/$id").place

    /**
     * Remembers a place, or adds the spot to the one of that name, in any case (API 1.18.0, `notes:all`). `ignored`
     * ignores it or stops ignoring it as it's remembered (1.20.0); null leaves it as it was.
     */
    suspend fun rememberPlace(name: String, lat: Double, lon: Double, ignored: Boolean? = null, idempotencyKey: String): RememberedPlace =
        send<RememberedPlaceAnswer>("POST", "v1/check-ins/places", body = encode(PlaceBody(name, lat, lon, ignored)), idempotencyKey = idempotencyKey).place

    /**
     * Renames a remembered place, or ignores it or stops ignoring it (`ignored`, API 1.20.0), or sets its whole list
     * of tags, by name (`tags`, 1.21.0), or any of them (`notes:all`). Ignored, no new stop there is kept and the
     * stays there are hidden; unignored, they show again. Tags go on each new stop there, and the ones already there
     * keep theirs: when the place gained a tag, the answer's `checkIns` counts them, to offer tagging them too
     * (Jamie's call 6, [tagCheckInsAt]).
     */
    suspend fun changePlace(
        id: String,
        name: String? = null,
        ignored: Boolean? = null,
        tags: List<Tag>? = null,
        idempotencyKey: String,
    ): RememberedPlace {
        require(name != null || ignored != null || tags != null) { "a name, ignored, tags, or more than one" }
        val change = PlaceChange(name, ignored, tags?.map { it.name.wellFormed() })
        return send<RememberedPlaceAnswer>("PATCH", "v1/check-ins/places/$id", body = encode(change), idempotencyKey = idempotencyKey).place
    }

    /**
     * Tags the stays already at a place, hidden ones too, for the `count` the owner was shown, and answers how many it
     * tagged (API 1.21.0, `notes:all`). Another count there now is `revision_mismatch`, with that count in
     * [ApiException.count], and nothing changes: ask again with the new number.
     */
    suspend fun tagCheckInsAt(id: String, tags: List<Tag>, count: Int, idempotencyKey: String): Int =
        send<CheckInsTagged>(
            "PATCH",
            "v1/check-ins/places/$id/check-ins",
            body = encode(PlaceCheckInsTag(tags.map { it.name.wellFormed() }, count)),
            idempotencyKey = idempotencyKey,
        ).tagged

    /**
     * A stay's whole list of tags, by name, set on every check-in in it, from the `revision` read; its name stays as it
     * is (API 1.21.0, `notes:write`: this token's own stays, or any with `notes:all`).
     */
    suspend fun tagCheckIn(id: String, tags: List<Tag>, revision: Int, idempotencyKey: String): CheckIn =
        send<CheckInWritten>(
            "PATCH",
            "v1/check-ins/$id",
            body = encode(CheckInTags(tags.map { it.name.wellFormed() }, revision)),
            idempotencyKey = idempotencyKey,
        ).checkIn

    /**
     * Delete existing check-ins here (API 1.20.0, `notes:all`): every stay at the place, hidden ones too, for the
     * `count` the owner was shown from [rememberedPlace]. Another count there now is `revision_mismatch`, with that
     * count in [ApiException.count], and nothing goes. The place stays. Answers how many went.
     */
    suspend fun deleteCheckInsAt(id: String, count: Int, idempotencyKey: String): Int =
        send<CheckInsDeleted>("DELETE", "v1/check-ins/places/$id/check-ins", query = listOf("count" to count.toString()), idempotencyKey = idempotencyKey).deleted

    /** Where the notes were (API 1.15.0, `notes:read` or `notes:all`): only a note's own place. `after` is the last page's `next`. */
    suspend fun mapPins(after: String? = null): MapPins =
        send("GET", "v1/map/pins", query = listOfNotNull("totals" to "false", after?.let { "after" to it }))

    /** A signed address for file `n` of a note, or its small copy. */
    suspend fun noteFile(date: String, id: String, n: Int, thumb: Boolean = false): FileAddress =
        send("GET", "v1/notes/$date/$id/media/$n", query = if (thumb) listOf("size" to "thumb") else emptyList())

    /** The bytes at a signed address, with no token sent. A path is the server's own (the dev server's). */
    suspend fun fetch(address: String, limit: Int = 16 * 1024 * 1024): ByteArray = request {
        val full = if (address.startsWith("/")) baseUrl.trimEnd('/') + address else address
        val connection = try {
            URI(full).toURL().openConnection() as HttpURLConnection
        } catch (e: Exception) {
            throw ApiException(0, "unreadable", Words.say(Phrase.ServerAddressBad))
        }
        try {
            connection.connectTimeout = 30_000
            connection.readTimeout = 60_000
            connection.useCaches = false
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("User-Agent", userAgent)
            val status = connection.responseCode
            if (status !in 200..299) throw ApiException(status, "http_$status", Words.say(Phrase.ServerRefused, status))
            val bytes = connection.inputStream.use { it.readNBytes(limit + 1) }
            if (bytes.size > limit) throw ApiException(status, "too_large", Words.say(Phrase.AnswerUnreadable))
            bytes
        } catch (e: IOException) {
            throw ApiException(0, "network", Words.say(Phrase.NetworkDown))
        } finally {
            connection.disconnect()
        }
    }

    /**
     * New words from the revision read. `tags`, by name, is the note's whole list from its tags field, with the
     * hashtags in `text` after them; null keeps the tags its old words didn't carry (API 1.21.0).
     */
    suspend fun editNote(date: String, id: String, text: String, revision: String, tags: List<String>? = null, idempotencyKey: String): NoteRef =
        send<Wrapped>(
            "PUT",
            "v1/notes/$date/$id",
            body = encode(EditBody(text.wellFormed(), revision, tags?.map { it.wellFormed() })),
            idempotencyKey = idempotencyKey,
        ).note

    /** Adds posted files to a note this token wrote, or with `notes:all` any note (with `media:write`). */
    suspend fun attachFiles(date: String, id: String, uploads: List<UploadRef>, idempotencyKey: String): NoteRef =
        send<Wrapped>("POST", "v1/notes/$date/$id/media", body = encode(AttachBody(uploads)), idempotencyKey = idempotencyKey).note

    /**
     * Takes file `n` off a note (API 1.17.0, `media:write`, and `notes:all` on
     * a note another channel wrote). The other files keep their numbers. A
     * note with no words keeps its last file: `text_required`.
     */
    suspend fun removeFile(date: String, id: String, n: Int, idempotencyKey: String): NoteRef =
        send<Wrapped>("DELETE", "v1/notes/$date/$id/media/$n", idempotencyKey = idempotencyKey).note

    suspend fun appendNote(date: String, id: String, text: String, idempotencyKey: String): NoteRef =
        send<Wrapped>("POST", "v1/notes/$date/$id/append", body = encode(AppendBody(text.wellFormed())), idempotencyKey = idempotencyKey).note

    suspend fun deleteNote(date: String, id: String, idempotencyKey: String) {
        send<Unit>("DELETE", "v1/notes/$date/$id", idempotencyKey = idempotencyKey)
    }

    suspend fun tags(): Tags = send("GET", "v1/tags")

    /** Every tag, most used first, by name, with what carries it (API 1.21.0, `notes:read` or `notes:all`). */
    suspend fun allTags(): TagTotals = send("GET", "v1/tags/all")

    /** The pins, by name (kept by name since API 1.21.0), at most 12. */
    suspend fun setPinned(pinned: List<String>, idempotencyKey: String): Tags =
        send("PUT", "v1/tags/pinned", body = encode(PinsBody(pinned)), idempotencyKey = idempotencyKey)

    suspend fun activity(
        after: String? = null,
        before: String? = null,
        kinds: List<String> = emptyList(),
        limit: Int = 30,
        from: String? = null,
        to: String? = null,
    ): ActivityPage {
        val query = buildList {
            from?.let { add("from" to it) }
            to?.let { add("to" to it) }
            add("limit" to limit.toString())
            after?.let { add("after" to it) }
            before?.let { add("before" to it) }
            if (kinds.isNotEmpty()) add("kinds" to kinds.joinToString(","))
        }
        return send("GET", "v1/activity", query = query)
    }

    /** A signed form for one file. Needs `media:write`. No receipt: a retry gets a new form, and an unused one expires. */
    suspend fun startUpload(start: UploadStart): UploadForm = send("POST", "v1/uploads", body = encode(start))

    /**
     * Posts a file on disk to its signed form, streamed, so it's never in
     * memory whole. The form goes to file storage, not to Release Notes, so
     * it carries no token and no cookie.
     */
    suspend fun postFile(file: File, name: String, form: UploadForm) = request {
        if (!file.exists()) throw ApiException(400, "file_missing", Words.say(Phrase.FileMissing))
        // S3's form is a full URL; the dev server's is a path on itself.
        val address = URI(baseUrl.trimEnd('/') + "/").resolve(form.url).toString()
        val boundary = "changelog-" + UUID.randomUUID()
        val connection = try {
            URI(address).toURL().openConnection() as HttpURLConnection
        } catch (e: Exception) {
            throw ApiException(0, "unreadable", Words.say(Phrase.UploadAddressBad))
        }
        try {
            connection.requestMethod = "POST"
            connection.connectTimeout = 30_000
            connection.readTimeout = 300_000
            connection.useCaches = false
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            connection.setRequestProperty("User-Agent", userAgent)
            connection.setFixedLengthStreamingMode(Multipart.length(form.fields, file, name, form.type, boundary))
            connection.outputStream.use { Multipart.write(form.fields, file, name, form.type, boundary, it) }
            val status = connection.responseCode
            if (status !in 200..299) {
                // A storage refusal (the form expired, the size was wrong) is worth one
                // more try with a new form (the Outbox makes the uploads again once, for the field), then
                // it is refused for good; only a storage outage is retried. Its body is storage's, never
                // shown. 422 so a 401 or 429 from storage isn't taken for Release Notes'.
                throw ApiException(if (status >= 500) status else 422, "upload_failed", Words.say(Phrase.UploadFailed), field = "uploads")
            }
        } catch (e: IOException) {
            throw ApiException(0, "network", Words.say(Phrase.NetworkDown))
        } finally {
            connection.disconnect()
        }
    }

    /**
     * Names the spot the phone is at, with the businesses nearby. Nothing is
     * kept until a note takes the place. Each is a lookup Release Notes pays
     * for, 100 a day: ask once a draft, never as words change.
     */
    suspend fun here(spot: Spot): Here = send("POST", "v1/places/here", body = encode(spot))

    // Upcoming, all needing the `upcoming` scope. Writes go at once, each with
    // a RequestKey, so a Save tapped again after a lost answer is the same save.

    /** Every date ahead, soonest first, each with the server's own line. */
    suspend fun upcoming(): UpcomingList = UpcomingList.from(send<JsonObject>("GET", "v1/upcoming"))

    /**
     * Adds, changes and removes dates, all or nothing. A refusal's `field`
     * names the entry (`add[0]`); `revision_mismatch` means read the list
     * again. A dry run saves nothing and needs no key.
     */
    suspend fun saveUpcoming(batch: UpcomingBatch, idempotencyKey: String?): UpcomingSaved =
        send("POST", "v1/upcoming/batch", body = encode(batch), idempotencyKey = idempotencyKey)

    /** Removes one date, from the revision read. */
    suspend fun deleteUpcoming(id: String, revision: Int, idempotencyKey: String) {
        send<Unit>("DELETE", "v1/upcoming/$id", query = listOf("revision" to revision.toString()), idempotencyKey = idempotencyKey)
    }

    /** The reminders each morning brings, from today through `days` ahead (at most 31). */
    suspend fun reminders(days: Int = ReminderPlan.DAYS): Reminders =
        send("GET", "v1/upcoming/reminders", query = listOf("days" to days.toString()))

    /** Sign out: the token revokes itself. */
    suspend fun revokeToken() {
        send<Unit>("DELETE", "v1/token")
    }

    // Transport

    @Serializable
    private data class Wrapped(val note: NoteRef)

    @Serializable
    private data class EditBody(val text: String, val revision: String, val tags: List<String>? = null)

    @Serializable
    private data class AppendBody(val text: String)

    @Serializable
    private data class AttachBody(val uploads: List<UploadRef>)

    @Serializable
    private data class PinsBody(val pinned: List<String>)

    /** Nulls are left out (`explicitNulls` off): the server takes no field it doesn't know, and a null isn't one. */
    @Serializable
    private data class PlaceBody(val name: String, val lat: Double, val lon: Double, val ignored: Boolean? = null)

    @Serializable
    private data class PlaceChange(val name: String? = null, val ignored: Boolean? = null, val tags: List<String>? = null)

    @Serializable
    private data class PlaceCheckInsTag(val tags: List<String>, val count: Int)

    @Serializable
    private data class CheckInsTagged(val tagged: Int = 0)

    /** Never a `name`: the stay's own stays as it is. */
    @Serializable
    private data class CheckInTags(val tags: List<String>, val revision: Int)

    private inline fun <reified T> encode(value: T): String = json.encodeToString(serializer<T>(), value)

    private suspend inline fun <reified T> send(
        method: String,
        path: String,
        query: List<Pair<String, String>> = emptyList(),
        body: String? = null,
        idempotencyKey: String? = null,
    ): T = send(serializer<T>(), method, path, query, body, idempotencyKey)

    private suspend fun <T> send(
        serializer: KSerializer<T>,
        method: String,
        path: String,
        query: List<Pair<String, String>>,
        body: String?,
        idempotencyKey: String?,
    ): T = request {
        val address = buildString {
            append(baseUrl.trimEnd('/')).append('/').append(path)
            if (query.isNotEmpty()) {
                append('?')
                append(query.joinToString("&") { (k, v) -> "${enc(k)}=${enc(v)}" })
            }
        }
        val connection = try {
            URI(address).toURL().openConnection() as HttpURLConnection
        } catch (e: Exception) {
            throw ApiException(0, "unreadable", Words.say(Phrase.ServerAddressBad))
        }
        try {
            connection.sendAs(method)
            connection.connectTimeout = 30_000
            connection.readTimeout = 30_000
            connection.useCaches = false
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("Authorization", "Bearer $token")
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("User-Agent", userAgent)
            idempotencyKey?.let { connection.setRequestProperty("Idempotency-Key", it) }
            if (body != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val status = connection.responseCode
            if (status !in 200..299) {
                val text = connection.errorStream?.use { it.readBytes().toString(Charsets.UTF_8) }.orEmpty()
                throw error(status, text, connection.getHeaderField("Retry-After"))
            }
            val text = connection.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
            @Suppress("UNCHECKED_CAST")
            if (serializer == Unit.serializer()) return@request Unit as T
            try {
                json.decodeFromString(serializer, text)
            } catch (e: Exception) {
                throw ApiException(status, "unreadable", Words.say(Phrase.AnswerUnreadable))
            }
        } catch (e: IOException) {
            throw ApiException(0, "network", Words.say(Phrase.NetworkDown))
        } finally {
            connection.disconnect()
        }
    }

    companion object {
        const val PRODUCTION = "https://notes.yourversionnumber.com"

        /** `tools/dev-server.ts` in the Release Notes repo, as the emulator reaches it. */
        const val DEV_SERVER = "http://10.0.2.2:8790"

        val json = Json {
            namingStrategy = JsonNamingStrategy.SnakeCase
            ignoreUnknownKeys = true
            explicitNulls = false
            encodeDefaults = true
        }

        private fun enc(s: String) = URLEncoder.encode(s, Charsets.UTF_8)

        /**
         * Sets the request's method. Android's HttpURLConnection (OkHttp's) sends PATCH; Java's own refuses it,
         * so on a JVM (the kit's tests) it's set beneath, which needs `--add-opens java.base/java.net=ALL-UNNAMED`
         * (kit/build.gradle.kts gives the tests that).
         */
        private fun HttpURLConnection.sendAs(method: String) {
            try {
                requestMethod = method
            } catch (e: ProtocolException) {
                if (method != "PATCH") throw e
                HttpURLConnection::class.java.getDeclaredField("method").apply { isAccessible = true }.set(this, method)
            }
        }

        internal fun error(status: Int, body: String, retryAfter: String?): ApiException {
            val seconds = retryAfter?.trim()?.toLongOrNull()
            val parsed = runCatching { json.decodeFromString(ErrorBody.serializer(), body) }.getOrNull()
            if (parsed != null) {
                val e = parsed.error
                return ApiException(status, e.code, e.message, e.field, e.revision?.contentOrNull, seconds, e.count)
            }
            val code = if (status >= 500) "unavailable" else "http_$status"
            val message = if (status >= 500) Words.say(Phrase.ServerUnavailable) else Words.say(Phrase.ServerRefused, status)
            return ApiException(status, code, message, retryAfterSeconds = seconds)
        }
    }
}

private val REPLACEMENT = Char(0xFFFD)

/**
 * A note's words with each lone half of a surrogate pair (half an emoji, cut
 * by a paste) made U+FFFD. A JSON body holding one is refused (API 1.7.0), and
 * a note that can never be sent would sit in the queue for good.
 */
internal fun String.wellFormed(): String {
    val out = StringBuilder(length)
    var i = 0
    while (i < length) {
        val c = this[i]
        when {
            Character.isHighSurrogate(c) && i + 1 < length && Character.isLowSurrogate(this[i + 1]) -> {
                out.append(c).append(this[i + 1])
                i += 2
            }
            Character.isSurrogate(c) -> {
                out.append(REPLACEMENT)
                i++
            }
            else -> {
                out.append(c)
                i++
            }
        }
    }
    return out.toString()
}
