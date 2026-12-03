package com.lanfs.server

import com.lanfs.server.ApiError.Code
import com.lanfs.storage.Entry
import com.lanfs.storage.RelPath
import com.lanfs.storage.Storage
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeParseException
import java.time.temporal.ChronoUnit

/** JSON endpoints for scripts and AI agents. [LLMS_TXT], served at `/llms.txt`, is their documentation. */
object Api {
    const val SCAN_BUDGET = 200_000

    private val NAME_ORDER = BrowseOptions.from(emptyMap())

    fun list(storage: Storage, query: Map<String, String>): Response = respond {
        rejectUnknown(query, listOf("path"))
        val path = parsePath(query["path"], "path")
        requireDirectory(storage, path)
        val children = storage.list(path) ?: throw ApiError(Code.FORBIDDEN_PATH, "cannot read directory: $path")
        "{\"path\":${jsonString(path.toString())},\"entries\":${jsonArray(FileRoutes.sort(children, NAME_ORDER))}}"
    }

    fun search(storage: Storage, query: Map<String, String>): Response = respond {
        val q = SearchQuery.parse(query)
        requireDirectory(storage, q.under)
        val page = walk(storage, q)
        val cursor = page.nextCursor?.let { "\"$it\"" } ?: "null"
        "{\"results\":${jsonArray(page.results)},\"next_cursor\":$cursor,\"scanned\":${page.scanned},\"truncated\":${page.truncated}}"
    }

    fun startWarm(storage: Storage, warmer: ThumbWarmer, query: Map<String, String>): Response = respond(202) {
        rejectUnknown(query, listOf("under"))
        val under = parsePath(query["under"], "under")
        requireDirectory(storage, under)
        warmJson(warmer.start(under))
    }

    fun warmState(warmer: ThumbWarmer): Response = Response.json(200, warmJson(warmer.state))

    fun cancelWarm(warmer: ThumbWarmer): Response = Response.json(200, warmJson(warmer.cancel()))

    fun llmsTxt(): Response = Response.text(200, LLMS_TXT)

    fun unknownEndpoint(path: String): Response =
        errorResponse(ApiError(Code.NOT_FOUND, "no such endpoint: $path. Read /llms.txt for the API."))

    fun methodNotAllowed(path: String, allow: String): Response =
        errorResponse(ApiError(Code.METHOD_NOT_ALLOWED, "$path only answers $allow. Read /llms.txt for the API."))
            .header("Allow", allow)

    /**
     * Visits entries below [SearchQuery.under] depth first, each folder's children in
     * /api/list order, so a cursor (a count of matches) points at the same place on every call.
     * Stops after [budget] visited entries.
     */
    fun walk(storage: Storage, q: SearchQuery, budget: Int = SCAN_BUDGET): SearchPage {
        val pending = ArrayDeque<Entry>()
        fun enqueueChildren(dir: RelPath) {
            storage.list(dir)?.let { pending.addAll(0, FileRoutes.sort(it, NAME_ORDER)) }
        }
        enqueueChildren(q.under)
        val results = ArrayList<Entry>()
        var skipped = 0
        var scanned = 0
        while (pending.isNotEmpty()) {
            if (scanned == budget) return SearchPage(results, nextCursor = null, scanned, truncated = true)
            val entry = pending.removeFirst()
            scanned++
            if (q.matches(entry)) when {
                skipped < q.offset -> skipped++
                results.size < q.limit -> results += entry
                else -> return SearchPage(results, nextCursor = q.offset + q.limit, scanned, truncated = false)
            }
            if (entry.isDirectory) enqueueChildren(entry.path)
        }
        return SearchPage(results, nextCursor = null, scanned, truncated = false)
    }

    private inline fun respond(status: Int = 200, json: () -> String): Response =
        try {
            Response.json(status, json())
        } catch (e: ApiError) {
            errorResponse(e)
        }

    private fun errorResponse(e: ApiError) =
        Response.json(e.code.status, "{\"error\":${jsonString(e.code.name.lowercase())},\"message\":${jsonString(e.message)}}")

    private fun requireDirectory(storage: Storage, path: RelPath) {
        val entry = storage.stat(path) ?: throw ApiError(Code.NOT_FOUND, "not found: $path")
        if (!entry.isDirectory) throw ApiError(Code.NOT_A_DIRECTORY, "not a directory: $path")
    }

    private fun warmJson(s: WarmState): String = when (s) {
        WarmState.Idle -> "{\"state\":\"idle\"}"
        is WarmState.Running -> "{\"state\":\"running\",\"under\":${jsonString(s.under.toString())},\"total\":${s.total}," +
            "\"done\":${s.done},\"generated\":${s.generated},\"failed\":${s.failed}}"
        is WarmState.Finished -> "{\"state\":\"finished\",\"under\":${jsonString(s.under.toString())},\"total\":${s.total}," +
            "\"generated\":${s.generated},\"failed\":${s.failed},\"stop\":\"${s.stop.name.lowercase()}\"}"
    }

    private fun jsonArray(entries: List<Entry>) = entries.joinToString(",", "[", "]") { entryJson(it) }

    private fun entryJson(e: Entry): String = buildString {
        append("{\"path\":").append(jsonString(e.path.toString()))
        append(",\"name\":").append(jsonString(e.name))
        append(",\"type\":").append(if (e.isDirectory) "\"dir\"" else "\"file\"")
        if (!e.isDirectory) append(",\"size\":").append(e.size)
        // Storage reports 0 when the modification time is unknown.
        val modified = if (e.lastModified == 0L) "null" else jsonString(Instant.ofEpochMilli(e.lastModified).truncatedTo(ChronoUnit.SECONDS).toString())
        append(",\"modified\":").append(modified)
        if (!e.isDirectory) {
            append(",\"mime\":").append(jsonString(Mime.of(e.name)))
            append(",\"raw\":").append(jsonString("/raw?path=" + Http.encode(e.path.toString())))
        }
        append('}')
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
}

class ApiError(val code: Code, override val message: String) : Exception(message) {
    /** Sent as `error`, lower-cased. */
    enum class Code(val status: Int) { FORBIDDEN_PATH(403), NOT_FOUND(404), NOT_A_DIRECTORY(400), BAD_REQUEST(400), METHOD_NOT_ALLOWED(405) }
}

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
    fun matches(e: Entry): Boolean {
        if (isDirectory != null && e.isDirectory != isDirectory) return false
        if (e.isDirectory && (extensions.isNotEmpty() || minSize != null || maxSize != null)) return false
        if ((after != null || before != null) && e.lastModified == 0L) return false
        return terms.all { e.name.contains(it, ignoreCase = true) } &&
            (extensions.isEmpty() || Mime.extension(e.name) in extensions) &&
            (after == null || e.lastModified >= after) &&
            (before == null || e.lastModified < before) &&
            (minSize == null || e.size >= minSize) &&
            (maxSize == null || e.size <= maxSize)
    }

    companion object {
        const val DEFAULT_LIMIT = 100
        const val MAX_LIMIT = 1000
        val PARAMS = listOf("q", "under", "type", "ext", "after", "before", "min_size", "max_size", "limit", "cursor")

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

    {"path":"DCIM/Camera/IMG_1.jpg","name":"IMG_1.jpg","type":"file","size":123,"modified":"2026-12-01T08:30:00Z","mime":"image/jpeg","raw":"/raw?path=DCIM%2FCamera%2FIMG_1.jpg"}

- `type` is `file` or `dir`. Folders have no `size`, `mime`, or `raw`.
- `size` is in bytes.
- `modified` is UTC with second precision, or null when the phone does not report it.
- `raw` is the download URL without BASE.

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
| `after` | Modified at or after this time: `2026-12-01` (midnight UTC) or `2026-12-01T08:30:00Z`. |
| `before` | Modified before this time. Same formats as `after`. |
| `min_size` | Smallest size in bytes. Files only. |
| `max_size` | Largest size in bytes. Files only. |
| `limit` | Results per page, 1 to 1000. Default: 100. |
| `cursor` | The `next_cursor` value from the previous page. |

When you send a "files only" parameter, folders never match. Entries with an unknown `modified` never match `after` or `before`.

    {"results":[ENTRY, ...],"next_cursor":"100","scanned":5234,"truncated":false}

- Results come in a fixed order. Within each folder, entries follow the /api/list order, and a folder's contents come right after the folder.
- `next_cursor` is null on the last page. For the next page, repeat the request with `cursor` set to it and every other parameter unchanged.
- `scanned` is the number of entries the server looked at.
- One request looks at 200000 entries at most. If it stops at that limit, `truncated` is true, `next_cursor` is null, and matches may be missing. Narrow `under` or add filters, then search again.
- Folders the phone cannot read are skipped.

## GET /raw?path=FILE

Returns the file bytes with a matching `Content-Type`. Supports one `Range: bytes=START-END` per request (206), `If-None-Match` with the `ETag` (304), and HEAD. Add `&dl=1` to get `Content-Disposition: attachment`.

## GET /thumb?path=FILE

Returns a JPEG thumbnail of an image, 320 px on the longest edge. Add `&size=l` for a 2048 px preview, which also works for HEIC and DNG. Returns 404 for files without a thumbnail.

## POST /api/thumbs/warm?under=FOLDER

Makes the 320 px /thumb thumbnails for every image below `under` ahead of time, so a person who opens those folders sees them at once. Default `under`: the shared folder. The phone works in the background, newest images first, and the request returns 202 with the job state right away. Starting the folder that is already running changes nothing. Starting another folder cancels the running job.

## GET /api/thumbs/warm

Returns the job state:

    {"state":"idle"}
    {"state":"running","under":"DCIM","total":5678,"done":1234,"generated":1200,"failed":2}
    {"state":"finished","under":"DCIM","total":5678,"generated":5600,"failed":3,"stop":"complete"}

- `total` is the number of images found. It is 0 while the phone is still scanning the folder.
- `done` counts the images handled so far.
- `generated` counts the thumbnails this job made. Images that already had one are not counted, so a repeated job reports few or none.
- `failed` counts images the phone could not decode.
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

    # Make the thumbnails for DCIM ahead of time, then check on the job.
    curl -s -X POST "${'$'}BASE/api/thumbs/warm?under=DCIM"
    curl -s "${'$'}BASE/api/thumbs/warm"

    # Download the first PDF whose name contains "invoice".
    raw=${'$'}(curl -s "${'$'}BASE/api/search?q=invoice&ext=pdf&limit=1" | jq -r '.results[0].raw')
    curl -OJ "${'$'}BASE${'$'}raw"

`curl -J` saves under the `filename=` name, which replaces non-ASCII characters with `_`. To keep a name such as `说明 1.txt`, save with `-o` and the entry's `name`.
""".trimStart()
