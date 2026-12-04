package com.lanfs.server

import com.lanfs.meta.MediaMeta
import com.lanfs.meta.MediaKind
import com.lanfs.meta.MetaCache
import com.lanfs.server.ApiError.Code
import com.lanfs.storage.Entry
import com.lanfs.storage.RelPath
import com.lanfs.storage.Storage
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeParseException
import java.time.temporal.ChronoUnit

/**
 * JSON endpoints for scripts and AI agents. [LLMS_TXT], served at `/llms.txt`, is their documentation.
 *
 * [zone] is the phone's time zone, used for EXIF times recorded without an offset.
 * [metaTimeBudgetMs] bounds how long one search spends reading file headers before it returns a
 * short page with a cursor to continue; the work is cached, so the next page starts where it stopped.
 */
class Api(
    private val storage: Storage,
    private val meta: MetaCache,
    private val zone: () -> ZoneId = { ZoneId.systemDefault() },
    private val metaTimeBudgetMs: Long = META_TIME_BUDGET_MS,
    private val lookahead: Int = LOOKAHEAD,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    fun list(query: Map<String, String>): Response = respond {
        rejectUnknown(query, listOf("path"))
        val path = parsePath(query["path"], "path")
        requireDirectory(path)
        val children = storage.list(path) ?: throw ApiError(Code.FORBIDDEN_PATH, "cannot read directory: $path")
        val sorted = FileRoutes.sort(children, NAME_ORDER)
        "{\"path\":${jsonString(path.toString())},\"entries\":${jsonArray(sorted, metaFor(sorted))}}"
    }

    fun search(query: Map<String, String>): Response = respond {
        val q = SearchQuery.parse(query)
        requireDirectory(q.under)
        val page = walk(q)
        val cursor = page.nextCursor?.let { "\"$it\"" } ?: "null"
        "{\"results\":${jsonArray(page.results, metaFor(page.results))},\"next_cursor\":$cursor," +
            "\"scanned\":${page.scanned},\"truncated\":${page.truncated},\"time_zone\":${jsonString(zone().id)}}"
    }

    fun startWarm(warmer: ThumbWarmer, query: Map<String, String>): Response = respond(202) {
        rejectUnknown(query, listOf("under"))
        val under = parsePath(query["under"], "under")
        requireDirectory(under)
        warmJson(warmer.start(under))
    }

    /**
     * Visits entries below [SearchQuery.under] depth first, each folder's children in
     * /api/list order, so a cursor (a count of matches) points at the same place on every call.
     * Stops after [budget] visited entries, or once reading headers has used up [metaTimeBudgetMs].
     *
     * Headers are read only for images and videos a `time=taken` bound has to test, and only after
     * every cheaper filter passed: the next [lookahead] such files at a time, in parallel.
     */
    fun walk(q: SearchQuery, budget: Int = SCAN_BUDGET): SearchPage {
        val zone = zone()
        val deadline = clock() + metaTimeBudgetMs
        var batches = 0
        val pending = ArrayDeque<Entry>()
        fun enqueueChildren(dir: RelPath) {
            storage.list(dir)?.let { pending.addAll(0, FileRoutes.sort(it, NAME_ORDER)) }
        }
        fun needsRead(e: Entry) = q.needsMeta(e) && q.matchesIgnoringTime(e) && meta.cached(e) == null
        enqueueChildren(q.under)
        val results = ArrayList<Entry>()
        var skipped = 0
        var scanned = 0
        while (pending.isNotEmpty()) {
            if (scanned == budget) return SearchPage(results, nextCursor = null, scanned, truncated = true)
            val entry = pending.first()
            var info: MediaMeta? = null
            if (q.needsMeta(entry) && q.matchesIgnoringTime(entry)) {
                info = meta.cached(entry)
                if (info == null) {
                    // Out of time: hand back what we have. The cursor counts matches, so it resumes here.
                    if (batches > 0 && clock() >= deadline) {
                        return SearchPage(results, nextCursor = q.offset + results.size, scanned, truncated = false)
                    }
                    val batch = pending.asSequence().take(lookahead).filter(::needsRead).toList()
                    info = meta.getAll(batch)[entry]
                    batches++
                }
            }
            pending.removeFirst()
            scanned++
            if (q.matches(entry, info, zone)) when {
                skipped < q.offset -> skipped++
                results.size < q.limit -> results += entry
                else -> return SearchPage(results, nextCursor = q.offset + q.limit, scanned, truncated = false)
            }
            if (entry.isDirectory) enqueueChildren(entry.path)
        }
        return SearchPage(results, nextCursor = null, scanned, truncated = false)
    }

    /** Reads (or recalls) metadata for the images and videos among [entries] and persists anything new. */
    private fun metaFor(entries: List<Entry>): Map<Entry, MediaMeta> =
        meta.getAll(entries.filter { MediaKind.of(it) != null }).also { meta.save() }

    private fun requireDirectory(path: RelPath) {
        val entry = storage.stat(path) ?: throw ApiError(Code.NOT_FOUND, "not found: $path")
        if (!entry.isDirectory) throw ApiError(Code.NOT_A_DIRECTORY, "not a directory: $path")
    }

    companion object {
        const val SCAN_BUDGET = 200_000

        /** Long enough to read a few thousand photos over SAF, short enough for an agent's HTTP timeout. */
        const val META_TIME_BUDGET_MS = 10_000L

        /** Files read together: enough to keep [MetaCache]'s threads busy, few enough that little is read past the page. */
        const val LOOKAHEAD = 64

        private val NAME_ORDER = BrowseOptions.from(emptyMap())

        fun unknownEndpoint(path: String): Response =
            errorResponse(ApiError(Code.NOT_FOUND, "no such endpoint: $path. Read /llms.txt for the API."))

        fun warmState(warmer: ThumbWarmer): Response = Response.json(200, warmJson(warmer.state))

        fun cancelWarm(warmer: ThumbWarmer): Response = Response.json(200, warmJson(warmer.cancel()))

        fun methodNotAllowed(path: String, allow: String): Response =
            errorResponse(ApiError(Code.METHOD_NOT_ALLOWED, "$path only answers $allow. Read /llms.txt for the API."))
                .header("Allow", allow)

        fun llmsTxt(): Response = Response.text(200, LLMS_TXT)
    }

    private inline fun respond(status: Int = 200, json: () -> String): Response =
        try {
            Response.json(status, json())
        } catch (e: ApiError) {
            errorResponse(e)
        }

    private fun jsonArray(entries: List<Entry>, meta: Map<Entry, MediaMeta>) =
        entries.joinToString(",", "[", "]") { entryJson(it, meta[it]) }

    private fun entryJson(e: Entry, m: MediaMeta?): String = buildString {
        append("{\"path\":").append(jsonString(e.path.toString()))
        append(",\"name\":").append(jsonString(e.name))
        append(",\"type\":").append(if (e.isDirectory) "\"dir\"" else "\"file\"")
        if (!e.isDirectory) append(",\"size\":").append(e.size)
        // Storage reports 0 when the modification time is unknown.
        val modified = if (e.lastModified == 0L) "null" else jsonString(Instant.ofEpochMilli(e.lastModified).truncatedTo(ChronoUnit.SECONDS).toString())
        append(",\"modified\":").append(modified)
        val kind = MediaKind.of(e)
        if (kind != null) {
            val media = m ?: MediaMeta.EMPTY
            append(",\"taken\":").append(media.takenText()?.let(::jsonString) ?: "null")
            append(",\"width\":").append(media.width ?: "null")
            append(",\"height\":").append(media.height ?: "null")
            // Seconds with millisecond precision: 12.345.
            if (kind == MediaKind.VIDEO) append(",\"duration\":").append(media.durationMs?.let { BigDecimal.valueOf(it, 3).toPlainString() } ?: "null")
        }
        if (!e.isDirectory) {
            append(",\"mime\":").append(jsonString(Mime.of(e.name)))
            append(",\"raw\":").append(jsonString("/raw?path=" + Http.encode(e.path.toString())))
        }
        if (kind != null) append(",\"thumb\":").append(jsonString("/thumb?path=" + Http.encode(e.path.toString())))
        append('}')
    }

}

private fun errorResponse(e: ApiError) =
    Response.json(e.code.status, "{\"error\":${jsonString(e.code.name.lowercase())},\"message\":${jsonString(e.message)}}")

private fun warmJson(s: WarmState): String = when (s) {
    WarmState.Idle -> "{\"state\":\"idle\"}"
    is WarmState.Running -> "{\"state\":\"running\",\"under\":${jsonString(s.under.toString())},\"total\":${s.total}," +
        "\"done\":${s.done},\"generated\":${s.generated},\"failed\":${s.failed}}"
    is WarmState.Finished -> "{\"state\":\"finished\",\"under\":${jsonString(s.under.toString())},\"total\":${s.total}," +
        "\"generated\":${s.generated},\"failed\":${s.failed},\"stop\":\"${s.stop.name.lowercase()}\"}"
}

private fun jsonString(s: String): String = buildString(s.length + 2) {
    append('"')
    for (c in s) when {
        c == '"' -> append("\\\"")
        c == '\\' -> append("\\\\")
        c < ' ' -> append("\\u%04x".format(c.code))
        else -> append(c)
    }
    append('"')
}

class ApiError(val code: Code, override val message: String) : Exception(message) {
    /** Sent as `error`, lower-cased. */
    enum class Code(val status: Int) { FORBIDDEN_PATH(403), NOT_FOUND(404), NOT_A_DIRECTORY(400), BAD_REQUEST(400), METHOD_NOT_ALLOWED(405) }
}

enum class TimeBasis { MODIFIED, TAKEN }

class SearchPage(val results: List<Entry>, val nextCursor: Int?, val scanned: Int, val truncated: Boolean)

/** A parsed `/api/search` request. Unset filters match everything; set filters must all match. */
data class SearchQuery(
    /** Words that must all appear in the name, ignoring case. */
    val terms: List<String> = emptyList(),
    val under: RelPath = RelPath.ROOT,
    /** null matches files and folders. */
    val isDirectory: Boolean? = null,
    /** Lower-case, without the dot. Files only. */
    val extensions: Set<String> = emptySet(),
    /** Which time [after] and [before] test. */
    val time: TimeBasis = TimeBasis.MODIFIED,
    /** Epoch millis, inclusive. */
    val after: Long? = null,
    /** Epoch millis, exclusive. */
    val before: Long? = null,
    /** Bytes, files only. */
    val minSize: Long? = null,
    /** Bytes, files only. */
    val maxSize: Long? = null,
    val limit: Int = DEFAULT_LIMIT,
    /** Matches to skip, from the cursor. */
    val offset: Int = 0,
) {
    /** Whether [e]'s time filter depends on its capture time, which [matches] then needs. */
    fun needsMeta(e: Entry): Boolean =
        time == TimeBasis.TAKEN && (after != null || before != null) && MediaKind.of(e) != null

    /** Every filter except [after] and [before]: the ones that need no file content. */
    fun matchesIgnoringTime(e: Entry): Boolean {
        if (isDirectory != null && e.isDirectory != isDirectory) return false
        if (e.isDirectory && (extensions.isNotEmpty() || minSize != null || maxSize != null)) return false
        return terms.all { e.name.contains(it, ignoreCase = true) } &&
            (extensions.isEmpty() || Mime.extension(e.name) in extensions) &&
            (minSize == null || e.size >= minSize) &&
            (maxSize == null || e.size <= maxSize)
    }

    /**
     * With [TimeBasis.TAKEN], an image's or video's time is its capture time ([meta], an offset-less
     * one read in [zone]); everything else, and media without one, fall back to the mtime.
     */
    fun matches(e: Entry, meta: MediaMeta? = null, zone: ZoneId = ZoneOffset.UTC): Boolean {
        if (!matchesIgnoringTime(e)) return false
        if (after == null && before == null) return true
        val t = (if (time == TimeBasis.TAKEN) meta?.takenMillis(zone) else null)
            ?: e.lastModified.takeIf { it != 0L } // Storage reports 0 when it does not know.
            ?: return false
        return (after == null || t >= after) && (before == null || t < before)
    }

    companion object {
        const val DEFAULT_LIMIT = 100
        const val MAX_LIMIT = 1000
        val PARAMS = listOf("q", "under", "type", "ext", "time", "after", "before", "min_size", "max_size", "limit", "cursor")

        private val WHITESPACE = Regex("\\s+")

        /** Throws [ApiError] naming the first bad parameter. */
        fun parse(query: Map<String, String>): SearchQuery {
            rejectUnknown(query, PARAMS)
            fun value(name: String) = query[name]?.trim()?.ifEmpty { null }
            fun bad(name: String, rule: String): Nothing = throw ApiError(Code.BAD_REQUEST, "$name $rule")
            fun bytes(name: String) = value(name)?.let {
                it.toLongOrNull()?.takeIf { n -> n >= 0 } ?: bad(name, "must be a whole number of bytes")
            }
            fun time(name: String) = value(name)?.let {
                parseTime(it) ?: bad(name, "must be yyyy-MM-dd or an ISO-8601 time such as 2026-12-01T08:30:00Z (encode + as %2B)")
            }
            return SearchQuery(
                terms = value("q")?.split(WHITESPACE).orEmpty(),
                under = parsePath(query["under"], "under"),
                isDirectory = when (value("type")) {
                    null -> null
                    "file" -> false
                    "dir" -> true
                    else -> bad("type", "must be file or dir")
                },
                extensions = value("ext")?.split(',')
                    ?.map { it.trim().removePrefix(".").lowercase() }
                    ?.filter { it.isNotEmpty() }?.toSet().orEmpty(),
                time = when (value("time")) {
                    null, "modified" -> TimeBasis.MODIFIED
                    "taken" -> TimeBasis.TAKEN
                    else -> bad("time", "must be taken or modified")
                },
                after = time("after"),
                before = time("before"),
                minSize = bytes("min_size"),
                maxSize = bytes("max_size"),
                limit = value("limit")?.let {
                    it.toIntOrNull()?.takeIf { n -> n in 1..MAX_LIMIT } ?: bad("limit", "must be a whole number from 1 to $MAX_LIMIT")
                } ?: DEFAULT_LIMIT,
                offset = value("cursor")?.let {
                    it.toIntOrNull()?.takeIf { n -> n >= 0 } ?: bad("cursor", "must be a next_cursor value from an earlier response")
                } ?: 0,
            )
        }
    }
}

private fun rejectUnknown(query: Map<String, String>, known: List<String>) {
    val unknown = query.keys.firstOrNull { it !in known } ?: return
    throw ApiError(Code.BAD_REQUEST, "unknown parameter: $unknown. Known parameters: ${known.joinToString()}")
}

private fun parsePath(raw: String?, param: String): RelPath =
    RelPath.parse(raw) ?: throw ApiError(Code.FORBIDDEN_PATH, "invalid $param: $raw")

private fun parseTime(s: String): Long? = try {
    if (s.length == 10) LocalDate.parse(s).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
    else OffsetDateTime.parse(s).toInstant().toEpochMilli()
} catch (e: DateTimeParseException) {
    null
}

private val LLMS_TXT = """
# LanFS

> LanFS serves one folder of an Android phone over HTTP on the local network. Files are read-only, and there is no login. Start here: this file describes every endpoint an agent needs. Use the JSON endpoints. Do not scrape the HTML pages under /browse.

In the examples, BASE is the address you fetched this file from, such as http://192.168.1.50:8080. Every endpoint answers GET and HEAD, except the POST endpoints under /api/thumbs. A POST has no body: send its parameters in the query string.

## Paths

- A path is relative to the shared folder, with `/` between names: `DCIM/Camera/IMG_1.jpg`. The empty path is the shared folder itself.
- URL-encode paths and other values in query strings: `path=DCIM%2FCamera`. A raw `+` decodes to a space, so send a plus sign as `%2B`.
- A path that contains `..`, a backslash, or a control character gets 403.
- Use the `path` and `raw` values from API responses instead of building your own.

## Entry object

Both JSON endpoints describe each file or folder with this object:

    {"path":"DCIM/Camera/IMG_1.jpg","name":"IMG_1.jpg","type":"file","size":123,"modified":"2026-12-01T08:30:00Z","taken":"2024-03-05T14:22:10+08:00","width":3000,"height":4000,"mime":"image/jpeg","raw":"/raw?path=DCIM%2FCamera%2FIMG_1.jpg","thumb":"/thumb?path=DCIM%2FCamera%2FIMG_1.jpg"}
    {"path":"DCIM/Camera/VID_1.mp4","name":"VID_1.mp4","type":"file","size":45678901,"modified":"2026-12-01T08:31:00Z","taken":"2026-12-01T08:30:48Z","width":1080,"height":1920,"duration":12.345,"mime":"video/mp4","raw":"/raw?path=DCIM%2FCamera%2FVID_1.mp4","thumb":"/thumb?path=DCIM%2FCamera%2FVID_1.mp4"}

- `type` is `file` or `dir`. Folders have no `size`, `mime`, or `raw`.
- `size` is in bytes.
- `modified` is the file's modification time, UTC with second precision, or null when the phone does not report it. Copying, restoring, or saving a photo from a chat app changes it, so it is often not when the photo was taken.
- `raw` is the download URL without BASE.

Images (${MediaKind.IMAGE.extensions.joinToString(", ")}) and videos (${MediaKind.VIDEO.extensions.joinToString(", ")}) also have `taken`, `width`, `height`, and `thumb`. Videos also have `duration`. Other files and folders have none of these fields. `taken`, `width`, `height`, and `duration` are null when the file does not record them; photos saved from WeChat and other chat apps usually have no `taken`.

- `taken` is when the photo or video was taken, with second precision. For a photo it is EXIF DateTimeOriginal. When the camera also recorded OffsetTimeOriginal, the offset follows: `2024-03-05T14:22:10+08:00`. Without it, `taken` has no offset, `2024-03-05T14:22:10`, and is the camera's local wall-clock time. The server then treats it as the phone's current time zone, which /api/search reports as `time_zone`. For a video it is the creation time in the MP4 or MOV header, which is UTC: `2026-12-01T08:30:48Z`.
- `width` and `height` are in pixels as the photo or video is displayed: already swapped for photos stored rotated (EXIF orientation 5 to 8, or a HEIF rotation) and for portrait videos stored as landscape frames with a rotation. For DNG they are the developed image's size.
- `duration` is the video's length in seconds, with millisecond precision: `12.345`. It is null for a fragmented MP4, whose header does not record it.
- WebM and MKV videos always have null `taken`, `width`, `height`, and `duration`: the server does not parse those formats. They still have a thumbnail.
- `thumb` is the URL of a JPEG thumbnail, 320 px on the longest edge, without BASE. For a video it is a frame near the 1 second mark. It returns 404 if the phone cannot decode the file.

## GET /api/list?path=FOLDER

Lists one folder. Folders come first, then files, each in natural name order (`IMG_2` before `IMG_10`).

    {"path":"DCIM","entries":[ENTRY, ...]}

## GET /api/search

Searches the tree below `under` and returns matching entries. All parameters are optional. An entry must match every parameter you send.

| Parameter | Meaning |
| --- | --- |
| `q` | Words separated by spaces. Each word must appear in the name, ignoring case. |
| `under` | Folder to search in. Default: the shared folder. The folder itself is never a result. |
| `type` | `file` or `dir`. Default: both. |
| `ext` | Comma-separated extensions, ignoring case: `jpg,heic`. Files only. |
| `time` | Which time `after` and `before` test: `modified` (default) or `taken`. See below. |
| `after` | At or after this time: `2026-12-01` (midnight UTC) or `2026-12-01T08:30:00Z`, `2026-12-01T00:00:00%2B08:00`. |
| `before` | Before this time. Same formats as `after`. |
| `min_size` | Smallest size in bytes. Files only. |
| `max_size` | Largest size in bytes. Files only. |
| `limit` | Results per page, 1 to 1000. Default: 100. |
| `cursor` | The `next_cursor` value from the previous page. |

When you send a "files only" parameter, folders never match.

With `time=modified`, `after` and `before` test `modified`. With `time=taken`, they test the `taken` time of images and videos, and fall back to `modified` for those without one and for everything else. In a result, a null or missing `taken` means the match used `modified`. An entry with neither time never matches `after` or `before`. To find photos by date, send `time=taken`, `ext=jpg,jpeg,heic,dng` (or the image types you want, plus `mp4,mov` for videos), and bounds with the offset of the place the photos were taken, such as `after=2024-03-05T00:00:00%2B08:00`.

    {"results":[ENTRY, ...],"next_cursor":"100","scanned":5234,"truncated":false,"time_zone":"Asia/Shanghai"}

- Results come in a fixed order. Within each folder, entries follow the /api/list order, and a folder's contents come right after the folder.
- `next_cursor` is null on the last page. For the next page, repeat the request with `cursor` set to it and every other parameter unchanged.
- A page can have fewer than `limit` results, even none, while `next_cursor` is not null. This happens with `time=taken` the first time the server reads a folder's photos and videos: after about 10 seconds of reading it returns what it has. Keep following `next_cursor` until it is null. The server remembers what it read, so later searches over the same photos are fast.
- `time_zone` is the phone's time zone, used for `taken` times without an offset.
- `scanned` is the number of entries the server looked at.
- One request looks at 200000 entries at most. If it stops at that limit, `truncated` is true, `next_cursor` is null, and matches may be missing. Narrow `under` or add filters, then search again.
- Folders the phone cannot read are skipped.

## GET /raw?path=FILE

Returns the file bytes with a matching `Content-Type`. Supports one `Range: bytes=START-END` per request (206), `If-None-Match` with the `ETag` (304), and HEAD. Add `&dl=1` to get `Content-Disposition: attachment`.

## GET /thumb?path=FILE

Returns a JPEG thumbnail of an image or video, 320 px on the longest edge. For a video it is a frame near the 1 second mark, or 10% in for clips shorter than 10 seconds. Add `&size=l` for a 2048 px preview, which also works for HEIC and DNG. Returns 404 for files without a thumbnail: folders, other files, and files the phone cannot decode.

## POST /api/thumbs/warm?under=FOLDER

Makes the 320 px /thumb thumbnails for every image and video below `under` ahead of time, so a person who opens those folders sees them at once. Default `under`: the shared folder. The phone works in the background, newest files first, and the request returns 202 with the job state right away. Starting the folder that is already running changes nothing. Starting another folder cancels the running job.

## GET /api/thumbs/warm

Returns the job state:

    {"state":"idle"}
    {"state":"running","under":"DCIM","total":5678,"done":1234,"generated":1200,"failed":2}
    {"state":"finished","under":"DCIM","total":5678,"generated":5600,"failed":3,"stop":"complete"}

- `total` is the number of images and videos found. It is 0 while the phone is still scanning the folder.
- `done` counts the files handled so far.
- `generated` counts the thumbnails this job made. Files that already had one are not counted, so a repeated job reports few or none.
- `failed` counts files the phone could not decode.
- `stop` says why the job ended: `complete`; `cache_full` when the thumbnail cache had no more room, after the newest images got theirs; `cancelled`; or `scan_truncated` when the folder holds more than 200000 entries and only the scanned ones got thumbnails.

## POST /api/thumbs/cancel

Cancels the running job and returns its state.

## Errors

Every /api error is JSON with a fixed `error` code. Errors from /raw and /thumb are plain text.

    {"error":"not_found","message":"not found: DCIM/x"}

| Status | `error` | Cause |
| --- | --- | --- |
| 400 | `bad_request` | Unknown or malformed parameter. `message` names it. |
| 400 | `not_a_directory` | `path` or `under` names a file. |
| 403 | `forbidden_path` | Invalid path, or a folder the phone cannot read. |
| 404 | `not_found` | No such path, or no such endpoint. |
| 405 | `method_not_allowed` | Wrong method, such as GET on /api/thumbs/cancel. The `Allow` header lists the right ones. |

## Examples

    BASE=http://192.168.1.50:8080

    # List a folder.
    curl -s "${'$'}BASE/api/list?path=DCIM%2FCamera"

    # JPEG and HEIC photos changed since 2026-12-01, 50 per page.
    curl -s "${'$'}BASE/api/search?under=DCIM&ext=jpg,heic&after=2026-12-01&limit=50"

    # Photos taken in 2024, Beijing time, every page.
    q="under=DCIM&ext=jpg,jpeg,heic,dng&time=taken&after=2024-01-01T00:00:00%2B08:00&before=2025-01-01T00:00:00%2B08:00&limit=1000"
    cursor=""
    while :; do
      page=${'$'}(curl -s "${'$'}BASE/api/search?${'$'}q${'$'}{cursor:+&cursor=${'$'}cursor}")
      echo "${'$'}page" | jq -c '.results[] | {path, taken, width, height}'
      cursor=${'$'}(echo "${'$'}page" | jq -r '.next_cursor // empty')
      [ -z "${'$'}cursor" ] && break
    done

    # Videos in DCIM longer than one minute, with their length and size.
    curl -s "${'$'}BASE/api/search?under=DCIM&ext=mp4,mov&limit=1000" | jq -c '.results[] | select(.duration > 60) | {path, duration, width, height}'

    # Make the thumbnails for DCIM ahead of time, then check on the job.
    curl -s -X POST "${'$'}BASE/api/thumbs/warm?under=DCIM"
    curl -s "${'$'}BASE/api/thumbs/warm"

    # Download the first PDF whose name contains "invoice".
    raw=${'$'}(curl -s "${'$'}BASE/api/search?q=invoice&ext=pdf&limit=1" | jq -r '.results[0].raw')
    curl -OJ "${'$'}BASE${'$'}raw"

`curl -J` saves under the `filename=` name, which replaces non-ASCII characters with `_`. To keep a name such as `说明 1.txt`, save with `-o` and the entry's `name`.
""".trimStart()
