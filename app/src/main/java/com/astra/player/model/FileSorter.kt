package com.astra.player.model

/**
 * Pure Kotlin directory sorting helper keeping folders ahead of media files, supporting natural
 * numeric name ordering, creation time, modified time, and file size in ascending or descending order.
 */
object FileSorter {

    fun sortEntries(
        entries: List<VirtualFile>,
        spec: FileSortSpec,
    ): List<VirtualFile> {
        if (entries.size <= 1) return entries
        val dirMultiplier = if (spec.direction == SortDirection.ASC) 1 else -1
        return entries.sortedWith(
            Comparator { a, b ->
                // Folders always stay above media files
                if (a.isDirectory != b.isDirectory) {
                    return@Comparator if (a.isDirectory) -1 else 1
                }
                val primary = when (spec.field) {
                    FileSortField.NAME -> compareNatural(a.name, b.name)
                    FileSortField.CREATED_TIME -> {
                        val ca = a.createdMs.takeIf { it > 0L } ?: a.lastModifiedMs
                        val cb = b.createdMs.takeIf { it > 0L } ?: b.lastModifiedMs
                        ca.compareTo(cb)
                    }
                    FileSortField.MODIFIED_TIME -> a.lastModifiedMs.compareTo(b.lastModifiedMs)
                    FileSortField.SIZE -> a.sizeBytes.compareTo(b.sizeBytes)
                }
                if (primary != 0) {
                    primary * dirMultiplier
                } else {
                    compareNatural(a.name, b.name) * dirMultiplier
                }
            }
        )
    }

    /**
     * Natural case-insensitive comparison so numbered filenames sort intuitively
     * (e.g. "ep2.mp4" < "ep10.mp4").
     */
    fun compareNatural(a: String, b: String): Int {
        var ia = 0
        var ib = 0
        val la = a.length
        val lb = b.length
        while (ia < la && ib < lb) {
            val ca = a[ia]
            val cb = b[ib]
            if (ca.isDigit() && cb.isDigit()) {
                var endA = ia
                while (endA < la && a[endA].isDigit()) endA++
                var endB = ib
                while (endB < lb && b[endB].isDigit()) endB++

                // Trim leading zeros for numeric magnitude comparison
                var nzA = ia
                while (nzA < endA && a[nzA] == '0') nzA++
                var nzB = ib
                while (nzB < endB && b[nzB] == '0') nzB++

                val sigLenA = endA - nzA
                val sigLenB = endB - nzB
                if (sigLenA != sigLenB) return sigLenA.compareTo(sigLenB)

                for (k in 0 until sigLenA) {
                    val diff = a[nzA + k].compareTo(b[nzB + k])
                    if (diff != 0) return diff
                }
                // Equal numeric value -> shorter raw digit run first (e.g. "2" before "02")
                val rawLenDiff = (endA - ia).compareTo(endB - ib)
                if (rawLenDiff != 0) return rawLenDiff

                ia = endA
                ib = endB
            } else {
                val diff = ca.lowercaseChar().compareTo(cb.lowercaseChar())
                if (diff != 0) return diff
                ia++
                ib++
            }
        }
        return (la - ia).compareTo(lb - ib)
    }
}
