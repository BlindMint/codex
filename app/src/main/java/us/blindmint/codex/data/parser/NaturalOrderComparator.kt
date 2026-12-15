package us.blindmint.codex.data.parser

/**
 * Compares two strings using natural ordering (alphanumeric sorting).
 * This respects numerical values within strings, e.g., "page2" < "page10".
 *
 * Based on the typical natural sorting algorithm used in Windows Explorer.
 */
object NaturalOrderComparator {
    fun compare(s1: String?, s2: String?): Int {
        if (s1 === s2) return 0
        if (s1 == null) return -1
        if (s2 == null) return 1

        var i1 = 0
        var i2 = 0
        val len1 = s1.length
        val len2 = s2.length

        while (i1 < len1 && i2 < len2) {
            val c1 = s1[i1]
            val c2 = s2[i2]

            // Check if both characters are digits
            if (Character.isDigit(c1) && Character.isDigit(c2)) {
                var end1 = i1
                var end2 = i2
                while (end1 < len1 && Character.isDigit(s1[end1])) end1++
                while (end2 < len2 && Character.isDigit(s2[end2])) end2++

                // Compare arbitrary-length digit runs without Long overflow (19+ digits safe)
                val cmp = compareDigitRuns(s1, i1, end1, s2, i2, end2)
                if (cmp != 0) return cmp

                i1 = end1
                i2 = end2
            } else {
                // Compare characters normally
                if (c1 != c2) {
                    return c1.compareTo(c2)
                }
                i1++
                i2++
            }
        }

        // If one string is a prefix of the other, the shorter one comes first
        return (len1 - i1).compareTo(len2 - i2)
    }

    private fun compareDigitRuns(
        s1: String, start1: Int, end1: Int,
        s2: String, start2: Int, end2: Int
    ): Int {
        var p1 = start1
        var p2 = start2
        while (p1 < end1 && s1[p1] == '0') p1++
        while (p2 < end2 && s2[p2] == '0') p2++

        val sigLen1 = end1 - p1
        val sigLen2 = end2 - p2
        if (sigLen1 != sigLen2) return sigLen1.compareTo(sigLen2)

        for (k in 0 until sigLen1) {
            val d1 = s1[p1 + k]
            val d2 = s2[p2 + k]
            if (d1 != d2) return d1.compareTo(d2)
        }
        return 0
    }
}