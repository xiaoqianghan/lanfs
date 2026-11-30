package com.lanfs.storage

/**
 * A normalized path relative to the storage root, e.g. `DCIM/Camera`.
 * The empty path is the root itself.
 *
 * Construction goes through [parse], which rejects anything that could escape
 * the root (`..`), so code holding a RelPath can join it onto a root safely.
 */
class RelPath private constructor(val segments: List<String>) {

    val isRoot: Boolean get() = segments.isEmpty()
    val name: String get() = segments.lastOrNull() ?: ""
    val parent: RelPath? get() = if (isRoot) null else RelPath(segments.dropLast(1))

    fun child(name: String): RelPath {
        require(isValidSegment(name)) { "invalid name: $name" }
        return RelPath(segments + name)
    }

    override fun toString(): String = segments.joinToString("/")
    override fun equals(other: Any?): Boolean = other is RelPath && other.segments == segments
    override fun hashCode(): Int = segments.hashCode()

    companion object {
        val ROOT = RelPath(emptyList())

        /**
         * Parses a client-supplied path. Leading/trailing/duplicate slashes and `.`
         * segments are dropped. Returns null if the path contains `..`, a backslash,
         * a NUL or other control character.
         */
        fun parse(raw: String?): RelPath? {
            if (raw.isNullOrEmpty()) return ROOT
            val out = ArrayList<String>()
            for (seg in raw.split('/')) {
                if (seg.isEmpty() || seg == ".") continue
                if (!isValidSegment(seg)) return null
                out.add(seg)
            }
            return RelPath(out)
        }

        private fun isValidSegment(seg: String): Boolean {
            if (seg.isEmpty() || seg == "." || seg == "..") return false
            return seg.none { it == '/' || it == '\\' || it.code < 0x20 || it.code == 0x7f }
        }
    }
}
