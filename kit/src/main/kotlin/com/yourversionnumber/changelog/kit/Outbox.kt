package com.yourversionnumber.changelog.kit

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/** What a queued write does. Every write goes through here, so a lost answer is resent under its key. */
@Serializable
sealed interface OutboxOperation {
    /** A new note, with the moment its words were typed. */
    @Serializable
    @SerialName("note")
    data class Note(val text: String, val date: String? = null, val writtenAt: String) : OutboxOperation

    /**
     * New words for a note this token wrote, from the revision it read, and its tags field's whole list by name
     * (API 1.21.0), or null to keep the tags its old words didn't carry. Null in a queue an earlier build saved.
     */
    @Serializable
    @SerialName("edit")
    data class Edit(
        val date: String,
        val id: String,
        val text: String,
        val revision: String,
        val tags: List<String>? = null,
    ) : OutboxOperation

    @Serializable
    @SerialName("delete")
    data class Delete(val date: String, val id: String) : OutboxOperation

    /**
     * Files added to a note already filed, queued after an edit made with
     * them. As for a new note, the bytes wait in the Outbox's folder and each
     * `upload` is saved before this goes, so every resend is the same request.
     */
    @Serializable
    @SerialName("attach")
    data class Attach(
        val date: String,
        val id: String,
        val files: List<QueuedFile>,
        /** Times the uploads were made again after the note found them gone. */
        val reuploads: Int = 0,
    ) : OutboxOperation {
        val ready: Boolean get() = files.all { it.upload != null }
    }

    /** One file taken off a note already filed: `n` is its number in the note's `media`, which never comes round again. */
    @Serializable
    @SerialName("remove-file")
    data class RemoveFile(val date: String, val id: String, val n: Int) : OutboxOperation

    /** A stop, a tap or the end of a stop, as the phone was told of it. */
    @Serializable
    @SerialName("check-in")
    data class CheckIn(val report: CheckInReport) : OutboxOperation

    @Serializable
    @SerialName("pins")
    data class Pins(val pinned: List<String>) : OutboxOperation

    /**
     * A new note with files. The files' bytes wait in the Outbox's folder;
     * each `upload` is filled in, and saved, before the note is sent, so
     * every resend is the same request.
     */
    @Serializable
    @SerialName("post")
    data class Post(
        val text: String,
        val date: String? = null,
        val writtenAt: String,
        val files: List<QueuedFile>,
        /** Times the uploads were made again after the note found them gone. */
        val reuploads: Int = 0,
        /** Where the phone was, named by Here when the note is sent if it wasn't named already. */
        val spot: Spot? = null,
        /** The place, as Here named it (with a business, if one was picked). */
        val place: DevicePlace? = null,
        /** Its tags by name, from the tags field and the sticky tag (API 1.21.0); its words' hashtags come after them. */
        val tags: List<String>? = null,
    ) : OutboxOperation {
        /** Every file posted and the place named: ready to send. */
        val ready: Boolean get() = files.all { it.upload != null } && (spot == null || place != null)

        val request: NoteRequest
            get() = NoteRequest(
                text = text.ifBlank { null },
                date = date,
                writtenAt = writtenAt,
                uploads = files.map { UploadRef(it.upload.orEmpty(), it.type, it.name) }.ifEmpty { null },
                place = place,
                tags = tags?.ifEmpty { null },
            )
    }
}

/** A write waiting to be sent. Its `id` is the request's idempotency key. */
@Serializable
data class OutboxItem(
    val id: String,
    val operation: OutboxOperation,
    val queuedAt: String,
    val attempts: Int = 0,
    /** Set when Release Notes refused it for good. It stays for the owner to fix or discard. */
    val refusal: String? = null,
    /**
     * The account it was written under (`/v1/me`'s `account`, API 1.4.0). It goes only to that account
     * ([isHeld]). Null for one an earlier build queued, until that build's token, still signed in, stamps it
     * (`Outbox.stamp`), or for one written with no account known.
     */
    val account: String? = null,
    /**
     * Writes made by one Save share a group: an edit and the files added with it. While one of the group is
     * refused, the rest wait behind it, so files never land on a note whose words were turned away, and
     * discarding one discards the group. Null for a lone write, or one an earlier build queued.
     */
    val group: String? = null,
) {
    val idempotencyKey: String get() = id

    val text: String?
        get() = when (operation) {
            is OutboxOperation.Note -> operation.text
            is OutboxOperation.Edit -> operation.text
            is OutboxOperation.Post -> operation.text
            else -> null
        }

    val isNote: Boolean get() = operation is OutboxOperation.Note || operation is OutboxOperation.Post

    val files: List<QueuedFile>
        get() = when (operation) {
            is OutboxOperation.Post -> operation.files
            is OutboxOperation.Attach -> operation.files
            else -> emptyList()
        }

    /**
     * Written under another account than the one [recipient] sends for, or under none known, which may be
     * another's. It never goes until the owner sends it to this account (`Outbox.move`) or discards it. Signed in
     * to its own account again, it goes as any other. As the iPhone app's `OutboxItem.isHeld`.
     */
    fun isHeld(recipient: OutboxRecipient): Boolean = recipient is OutboxRecipient.Account && account != recipient.id

    /**
     * Whether it can go to another account than the one it was written under: a new note, pins or a check-in
     * can; an edit, a delete or a change to a note's files changes a note that account holds, which no other
     * account's token may change.
     */
    val canMove: Boolean
        get() = when (operation) {
            is OutboxOperation.Note, is OutboxOperation.Post, is OutboxOperation.Pins, is OutboxOperation.CheckIn -> true
            is OutboxOperation.Edit, is OutboxOperation.Delete, is OutboxOperation.Attach, is OutboxOperation.RemoveFile -> false
        }
}

/** Whose waiting writes a run of the Outbox sends. */
sealed interface OutboxRecipient {
    /** The account the token signed in now opens (`/v1/me`'s `account`). Items written under any other, or under none known, are held. */
    data class Account(val id: String) : OutboxRecipient

    /** Every item: a server from before API 1.4.0, which names no account. */
    data object Anyone : OutboxRecipient
}

/** What Release Notes answered for each kind of write. */
sealed interface OutboxResult {
    data class Filed(val receipt: NoteReceipt) : OutboxResult
    data class Edited(val note: NoteRef) : OutboxResult
    data class Attached(val note: NoteRef) : OutboxResult
    data class FileRemoved(val note: NoteRef) : OutboxResult
    data class CheckedIn(val checkIn: com.yourversionnumber.changelog.kit.CheckIn) : OutboxResult

    /**
     * A stop at a place the owner ignores (API 1.20.0, `kept` false): nothing was stored, and the check-in the
     * answer showed names nothing, so it isn't kept here either. Done all the same. [place] is the ignored place's
     * name, when it named the stop, for a tap's "Not checked in".
     */
    data class CheckInNotKept(val place: String?) : OutboxResult
    data object Deleted : OutboxResult
    data class Pinned(val tags: Tags) : OutboxResult
}

data class SentItem(val item: OutboxItem, val result: OutboxResult)

data class FlushReport(
    val sent: List<SentItem> = emptyList(),
    val refused: List<OutboxItem> = emptyList(),
    /** Why sending stopped early: offline, rate limited, or signed out. The rest wait, in order. */
    val stopped: ApiException? = null,
)

/** The queue could not be written to storage. The write was not taken, so the caller keeps the words. */
class OutboxNotKept : Exception(Words.say(Phrase.NoteNotKept))

/**
 * Every write goes through here, online or not ("never lose a note"). Items
 * are kept as one JSON file in the app's own storage, oldest first, and a
 * note's files in `outbox-files` beside it. `file` null keeps everything in
 * memory (tests, previews), with files in `files` if given. `account` says
 * which account a write is written under as it is queued: the one the token
 * signed in opens, or null when none is known.
 */
class Outbox(private val file: File?, files: File? = null, private val account: () -> String? = { null }) {
    /** Where a queued note's files wait. */
    val filesFolder: File? = files ?: file?.parentFile?.let { File(it, "outbox-files") }

    private val mutex = Mutex()
    private val flushing = AtomicBoolean(false)
    // A newer build's queue or a temporary read failure must never look like
    // an empty queue to the writer or the attachment sweep.
    private var unreadable = false
    private val _items = MutableStateFlow(runCatching { load() }.getOrElse {
        unreadable = true
        emptyList()
    })

    val items: StateFlow<List<OutboxItem>> = _items.asStateFlow()

    /** Queues a write under the account signed in, answering only once it is on disk. */
    suspend fun enqueue(operation: OutboxOperation, now: OffsetDateTime = OffsetDateTime.now(), group: String? = null): OutboxItem {
        val writer = account()
        return mutex.withLock {
            val item = OutboxItem(UUID.randomUUID().toString(), operation, Timestamp.format(now), account = writer, group = group)
            commit(_items.value + item)
            item
        }
    }

    /** Queues a new note, stamped with the moment it was typed; with files or a place, a Post. */
    suspend fun enqueueNote(
        text: String,
        date: String? = null,
        writtenAt: OffsetDateTime = OffsetDateTime.now(),
        files: List<QueuedFile> = emptyList(),
        spot: Spot? = null,
        place: DevicePlace? = null,
        tags: List<Tag> = emptyList(),
    ): OutboxItem {
        val stamp = Timestamp.format(writtenAt)
        val op = if (files.isEmpty() && spot == null && place == null && tags.isEmpty()) {
            OutboxOperation.Note(text, date, stamp)
        } else {
            OutboxOperation.Post(
                text,
                date,
                stamp,
                files,
                spot = spot ?: place?.let { Spot(it.lat, it.lon, it.accuracyM) },
                place = place,
                tags = tags.map { it.name }.ifEmpty { null },
            )
        }
        return enqueue(op, writtenAt)
    }

    /** Where a queued file's bytes are. */
    fun fileFor(queued: QueuedFile): File? = filesFolder?.let { File(it, queued.fileName) }

    /** Keeps a file's bytes in the files folder, ready for a note. */
    fun keep(source: InputStream, queued: QueuedFile) {
        val target = fileFor(queued) ?: return
        try {
            target.parentFile?.mkdirs()
            source.use { input -> target.outputStream().use { input.copyTo(it) } }
        } catch (e: Exception) {
            target.delete()
            throw OutboxNotKept()
        }
    }

    /** Removes files' bytes: a draft's the owner took off, or a sent note's. */
    fun removeFiles(files: List<QueuedFile>) {
        for (f in files) fileFor(f)?.delete()
    }

    /** Removes files no queued note holds, except `keeping` (the draft's). */
    suspend fun sweep(keeping: Set<String> = emptySet()) = mutex.withLock {
        if (unreadable) return@withLock
        val held = _items.value.flatMap { it.files }.map { it.id }.toSet() + keeping
        filesFolder?.listFiles()?.forEach { if (it.name.substringBefore('.') !in held) it.delete() }
        Unit
    }

    /** Drops a write the owner gave up on, with its files, and with it the rest of its [OutboxItem.group]. */
    suspend fun discard(id: String) = mutex.withLock {
        val group = _items.value.firstOrNull { it.id == id }?.group
        val dropped = _items.value.filter { it.id == id || (group != null && it.group == group) }
        val ids = dropped.map { it.id }.toSet()
        val gone = dropped.flatMap { it.files }
        commit(_items.value.filterNot { it.id in ids })
        removeFiles(gone)
    }

    /** Waiting behind a refused write of its own group. */
    fun isBehindRefusal(item: OutboxItem, list: List<OutboxItem> = _items.value): Boolean =
        item.refusal == null && item.group != null && list.any { it.group == item.group && it.refusal != null }

    /**
     * Stamps every item with no account with [account]: items an earlier build queued, which were written under
     * the token still signed in. Answers how many, once they are on disk; throws [OutboxNotKept] if they couldn't
     * be, leaving them as they were.
     */
    suspend fun stamp(account: String): Int = mutex.withLock {
        val list = _items.value
        val unknown = list.count { it.account == null }
        if (unknown > 0) commit(list.map { if (it.account == null) it.copy(account = account) else it })
        unknown
    }

    /**
     * "Send to this account": a held item, at the owner's word, becomes [account]'s and goes in line where it
     * was. Its key is one that account has never seen (a receipt is the account's own). Its files are posted
     * again, since an upload is the account's own; its place (the names and the spot, as Here gave them) stays.
     * A refusal the other account gave is that account's: this one is asked afresh. An edit, a delete or a change
     * to a note's files can't move ([OutboxItem.canMove]). Throws [OutboxNotKept] if it couldn't be saved.
     */
    suspend fun move(id: String, account: String) = mutex.withLock {
        val list = _items.value
        val i = list.indexOfFirst { it.id == id }
        if (i < 0 || list[i].account == account || !list[i].canMove) return@withLock
        val item = list[i]
        val op = when (val old = item.operation) {
            is OutboxOperation.Post -> old.copy(files = old.files.map { it.copy(upload = null) }, reuploads = 0)
            else -> old
        }
        commit(list.toMutableList().also { it[i] = item.copy(operation = op, account = account, attempts = 0, refusal = null) })
    }

    /**
     * A refused note, edited by the owner, goes back in line under a new key:
     * the old key's receipt belongs to the request that was refused.
     */
    suspend fun retry(id: String, text: String) = mutex.withLock {
        val list = _items.value
        val i = list.indexOfFirst { it.id == id }
        if (i < 0) return@withLock
        val op = when (val old = list[i].operation) {
            is OutboxOperation.Note -> old.copy(text = text)
            // A file never posted whose bytes are gone goes; the rest still do.
            is OutboxOperation.Post -> old.copy(
                text = text,
                files = old.files.filterNot { it.upload == null && fileFor(it)?.exists() == false },
                reuploads = 0,
            )
            else -> return@withLock
        }
        val fixed = list[i].copy(id = UUID.randomUUID().toString(), operation = op, attempts = 0, refusal = null)
        commit(list.toMutableList().also { it[i] = fixed })
    }

    /**
     * Sends what is waiting for [recipient], oldest first; an item held for
     * another account is passed over and left as it is. A note with files is
     * first made ready by `prepare` (its files posted) and saved, so a resend
     * carries the same uploads under the same key. A refusal sets that item
     * aside and carries on; anything worth retrying stops the run so order is
     * kept. Items queued while a run is sending join that run. One run at a time.
     */
    suspend fun flush(
        prepare: (suspend (OutboxOperation.Post) -> OutboxOperation.Post)? = null,
        prepareAttach: (suspend (OutboxOperation.Attach) -> OutboxOperation.Attach)? = null,
        recipient: OutboxRecipient = OutboxRecipient.Anyone,
        send: suspend (OutboxItem) -> OutboxResult,
    ): FlushReport {
        if (!flushing.compareAndSet(false, true)) return FlushReport()
        val sent = mutableListOf<SentItem>()
        try {
            val refused = mutableListOf<OutboxItem>()
            val tried = mutableSetOf<String>()
            while (true) {
                var item = _items.value.firstOrNull {
                    it.refusal == null && it.id !in tried && !it.isHeld(recipient) && !isBehindRefusal(it)
                } ?: break
                tried += item.id
                try {
                    val post = item.operation as? OutboxOperation.Post
                    val attach = item.operation as? OutboxOperation.Attach
                    val ready: OutboxOperation? = when {
                        prepare != null && post != null && !post.ready -> prepare(post)
                        prepareAttach != null && attach != null && !attach.ready -> prepareAttach(attach)
                        else -> null
                    }
                    if (ready != null) {
                        // Saved before sending: from here on, every resend is this request.
                        // Unsaved, it doesn't go, or a relaunch would post other uploads
                        // under the same key.
                        when (keepReady(item.id, ready)) {
                            null -> continue
                            false -> return FlushReport(sent, refused, ApiException(507, "not_kept", OutboxNotKept().message!!))
                            true -> item = item.copy(operation = ready)
                        }
                    }
                    val result = send(item)
                    // Should the file not take this, it is resent after a relaunch under
                    // its own key, and the receipt answers it: still no second note.
                    update { list -> list.filterNot { it.id == item.id } }
                    sent += SentItem(item, result)
                    removeFiles(item.files)
                } catch (e: ApiException) {
                    // Uploads a note found gone (unused for a day, say) are made again
                    // once, under a new key: the old key's request was refused.
                    val post = item.operation as? OutboxOperation.Post
                    val attach = item.operation as? OutboxOperation.Attach
                    val again: OutboxOperation? = when {
                        e.field != "uploads" -> null
                        post != null && post.reuploads == 0 -> post.copy(files = post.files.map { it.copy(upload = null) }, reuploads = 1)
                        attach != null && attach.reuploads == 0 -> attach.copy(files = attach.files.map { it.copy(upload = null) }, reuploads = 1)
                        else -> null
                    }
                    if (again != null) {
                        val fresh = UUID.randomUUID().toString()
                        update { list -> list.map { if (it.id == item.id) it.copy(id = fresh, operation = again) else it } }
                        continue
                    }
                    if (e.retryable || e.signedOut) {
                        update { list -> list.map { if (it.id == item.id) it.copy(attempts = it.attempts + 1) else it } }
                        return FlushReport(sent, refused, e)
                    }
                    update { list ->
                        list.map {
                            if (it.id == item.id) it.copy(attempts = it.attempts + 1, refusal = e.message).also(refused::add) else it
                        }
                    }
                }
            }
            return FlushReport(sent, refused)
        } catch (e: OutboxNotKept) {
            return FlushReport(sent = sent, stopped = ApiException(507, "not_kept", e.message!!))
        } finally {
            flushing.set(false)
        }
    }

    /** Keeps an item's prepared form: true once it is on disk, false if it couldn't be written, null if it was discarded meanwhile. */
    private suspend fun keepReady(id: String, ready: OutboxOperation): Boolean? = mutex.withLock {
        val list = _items.value
        val i = list.indexOfFirst { it.id == id }
        if (i < 0) return@withLock null
        val next = list.toMutableList().also { it[i] = it[i].copy(operation = ready) }
        runCatching { commit(next) }.isSuccess
    }

    private suspend fun update(change: (List<OutboxItem>) -> List<OutboxItem>) = mutex.withLock {
        val next = change(_items.value)
        commit(next)
    }

    private fun commit(next: List<OutboxItem>) {
        if (unreadable) throw OutboxNotKept()
        save(next)
        _items.value = next
    }

    private fun load(): List<OutboxItem> {
        val f = file ?: return emptyList()
        if (!f.exists()) return emptyList()
        return store.decodeFromString(serializer, f.readText())
    }

    private fun save(list: List<OutboxItem>) {
        val f = file ?: return
        try {
            f.parentFile?.mkdirs()
            val tmp = File(f.parentFile, f.name + ".tmp")
            tmp.writeText(store.encodeToString(serializer, list))
            Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (e: Exception) {
            // Never logged: the queue holds words.
            throw OutboxNotKept()
        }
    }

    private companion object {
        val serializer = ListSerializer(OutboxItem.serializer())
        val store = Json { ignoreUnknownKeys = true }
    }
}

/** Sends one queued write under its own idempotency key. */
suspend fun Api.perform(item: OutboxItem): OutboxResult {
    val key = item.idempotencyKey
    return when (val op = item.operation) {
        is OutboxOperation.Note -> OutboxResult.Filed(createNote(NoteRequest(op.text, op.date, op.writtenAt), key))
        is OutboxOperation.Post -> OutboxResult.Filed(createNote(op.request, key))
        is OutboxOperation.Edit -> OutboxResult.Edited(editNote(op.date, op.id, op.text, op.revision, op.tags, key))
        is OutboxOperation.Attach ->
            OutboxResult.Attached(attachFiles(op.date, op.id, op.files.map { UploadRef(it.upload.orEmpty(), it.type, it.name) }, key))
        is OutboxOperation.CheckIn -> {
            val written = addCheckIn(op.report, key)
            if (written.kept) OutboxResult.CheckedIn(written.checkIn)
            else OutboxResult.CheckInNotKept(written.checkIn.label.takeIf { written.checkIn.namedBy == "place" })
        }
        is OutboxOperation.RemoveFile -> OutboxResult.FileRemoved(removeFile(op.date, op.id, op.n, key))
        is OutboxOperation.Delete -> {
            deleteNote(op.date, op.id, key)
            OutboxResult.Deleted
        }
        is OutboxOperation.Pins -> OutboxResult.Pinned(setPinned(op.pinned, key))
    }
}

/**
 * Posts a queued note's files, each asked for its form only as it goes, and
 * names its place, so it is ready to send. A place that can't be named (no
 * city for the spot, or the day's 100 spots used) is left off: a note is
 * never held back for its place.
 */
suspend fun Api.prepare(post: OutboxOperation.Post, outbox: Outbox): OutboxOperation.Post {
    val files = upload(post.files, outbox)
    val spot = post.spot
    if (spot != null && post.place == null) {
        val place = try {
            here(spot).place
        } catch (e: ApiException) {
            if (e.signedOut || (e.retryable && e.status != 429)) throw e
            null
        }
        return post.copy(files = files, spot = place?.let { spot }, place = place)
    }
    return post.copy(files = files)
}

/** Posts the files of a note already filed, each asked for its form only as it goes. */
suspend fun Api.prepare(attach: OutboxOperation.Attach, outbox: Outbox): OutboxOperation.Attach =
    attach.copy(files = upload(attach.files, outbox))

private suspend fun Api.upload(files: List<QueuedFile>, outbox: Outbox): List<QueuedFile> = files.map { queued ->
    if (queued.upload != null) return@map queued
    val bytes = outbox.fileFor(queued)?.takeIf { it.exists() }
        ?: throw ApiException(400, "file_missing", Words.say(Phrase.FileMissing))
    val form = startUpload(UploadStart(queued.name, queued.type, bytes.length()))
    postFile(bytes, queued.name, form)
    queued.copy(upload = form.upload, type = form.type)
}

object Timestamp {
    /** RFC 3339 with the local offset: "2026-10-28T23:58:40-05:00". */
    fun format(time: OffsetDateTime): String =
        time.truncatedTo(ChronoUnit.SECONDS).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)

    fun now(zone: ZoneId = ZoneId.systemDefault()): String = format(OffsetDateTime.now(zone))
}
