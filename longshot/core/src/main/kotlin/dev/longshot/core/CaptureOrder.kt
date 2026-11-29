// Copyright (c) 2026 LongShot contributors. Licensed under GPL-3.0.
// See LICENSE for the full text. Portions derived from garregusev/android-scroll-capture (MIT),
// see longshot/LICENSE-UPSTREAM-MIT.

package dev.longshot.core

/**
 * Puts the picked screenshots into the order they were captured.
 *
 * Users pick from a gallery grid and the selection order is whatever the grid was
 * showing, so 3-1-2 arrives as often as 1-2-3. Left alone that produces a stitched
 * image with the middle screen above the first, which looks like a stitcher bug.
 *
 * Order of evidence, strongest first:
 *  1. explicit user order (the UI's own reorder), when the caller says so;
 *  2. capture time from `DATE_ADDED` / `DATE_MODIFIED`, when EVERY input has one;
 *  3. the filename's timestamp or its numeric sequence;
 *  4. the incoming order, unchanged.
 *
 * Timestamps are only trusted when they cover the whole set: a partial timeline
 * sorts the known items correctly and dumps the rest at one end, which is worse
 * than not sorting at all. That partial case falls through to (3).
 */
object CaptureOrder {

    /** One input, as the sorter sees it. */
    data class Item(
        /** Stable id the caller can map back to a URI. */
        val id: String,
        /** Epoch millis from MediaStore, or 0 when absent. */
        val takenAtMillis: Long = 0L,
        /** Display name, e.g. `Screenshot_20251126-171900.png`. */
        val displayName: String = "",
    )

    enum class Source { UserOrder, Timestamp, Filename, Input }

    data class Sorted(
        val items: List<Item>,
        val source: Source,
        /** Non-fatal notes worth logging, e.g. `timestamp_missing: 3 of 5`. */
        val notes: List<String> = emptyList(),
    )

    /**
     * @param respectUserOrder when true the input order is kept as-is, because the
     *   user already dragged the rows into the order they want
     */
    fun sort(items: List<Item>, respectUserOrder: Boolean = false): Sorted {
        if (items.size < 2) return Sorted(items, Source.Input)

        if (respectUserOrder) return Sorted(items, Source.UserOrder)

        val timed = items.count { it.takenAtMillis > 0 }
        val notes = ArrayList<String>(2)
        if (timed == 0) {
            notes.add("timestamp_missing: ${items.size}")
        } else if (timed < items.size) {
            notes.add("timestamp_partial: ${items.size - timed} of ${items.size}")
        }

        if (timed == items.size) {
            val sorted = items.sortedWith(
                compareBy<Item> { it.takenAtMillis }.thenBy { naturalKey(it.displayName) }
            )
            return Sorted(sorted, Source.Timestamp, notes)
        }

        val anyFilenameTime = items.any { filenameMillis(it.displayName) != null }
        val source = if (anyFilenameTime) Source.Filename else Source.Input
        if (!anyFilenameTime) {
            // Nothing to sort by: say so rather than inventing an order.
            notes.add("order_kept_as_selected")
            return Sorted(items, Source.Input, notes)
        }
        val sorted = items.sortedWith(
            compareBy<Item> { filenameMillis(it.displayName) ?: Long.MAX_VALUE }
                .thenBy { naturalKey(it.displayName) }
        )
        notes.add("order_from_filename")
        return Sorted(sorted, source, notes)
    }

    /**
     * Epoch-ish value parsed from a screenshot filename, or null.
     *
     * Handles the shapes that actually occur: Android's
     * `Screenshot_20251126-171900`, Chinese ROMs' `截图_20251126_171900`, and a bare
     * `20251126_171900`. The absolute value does not matter, only that it orders
     * consistently within one device's naming.
     */
    fun filenameMillis(name: String): Long? {
        val m = Regex("""(20\d{2})(\d{2})(\d{2})[_\-\sT]?(\d{2})(\d{2})(\d{2})""").find(name)
            ?: return null
        val g = m.groupValues
        val y = g[1].toIntOrNull() ?: return null
        val mo = g[2].toIntOrNull() ?: return null
        val d = g[3].toIntOrNull() ?: return null
        val h = g[4].toIntOrNull() ?: return null
        val mi = g[5].toIntOrNull() ?: return null
        val s = g[6].toIntOrNull() ?: return null
        if (mo !in 1..12 || d !in 1..31 || h !in 0..23 || mi !in 0..59 || s !in 0..60) {
            return null
        }
        return (((y * 13L + mo) * 32L + d) * 24L + h) * 3_600_000L + mi * 60_000L + s * 1000L
    }

    /** Zero-pads digit runs so `shot10` sorts after `shot9`. */
    fun naturalKey(name: String): String {
        val sb = StringBuilder(name.length + 8)
        var i = 0
        while (i < name.length) {
            val c = name[i]
            if (c.isDigit()) {
                var j = i
                while (j < name.length && name[j].isDigit()) j++
                sb.append(name.substring(i, j).padStart(10, '0'))
                i = j
            } else {
                sb.append(c.lowercaseChar())
                i++
            }
        }
        return sb.toString()
    }
}

/**
 * Order-then-cap, as one decision.
 *
 * The two steps belong together: the cap must be applied AFTER sorting, otherwise
 * it keeps the first five the user happened to tap rather than the first five in
 * time. Keeping it out of the Android view model is what makes the rule testable.
 */
object CaptureSession {

    /** Result of preparing a pick for stitching. */
    data class Prepared(
        /** Items to stitch, already ordered and capped. */
        val items: List<CaptureOrder.Item>,
        /** How many were dropped by the cap; drives the persistent banner. */
        val droppedByCap: Int,
        val orderSource: CaptureOrder.Source,
        val notes: List<String>,
    ) {
        val truncated: Boolean get() = droppedByCap > 0
    }

    /**
     * @param maxScreens the hard cap (5 in the product)
     * @param respectUserOrder keep the caller's order, e.g. frames out of a scroll
     *   capture which are already in the one correct order
     */
    fun prepare(
        picked: List<CaptureOrder.Item>,
        maxScreens: Int = PostSession.MAX_SCREENS,
        respectUserOrder: Boolean = false,
    ): Prepared {
        require(maxScreens > 0) { "maxScreens must be positive" }
        val sorted = CaptureOrder.sort(picked, respectUserOrder)
        val kept = sorted.items.take(maxScreens)
        val dropped = sorted.items.size - kept.size
        val notes = ArrayList(sorted.notes)
        if (dropped > 0) notes.add("cap_dropped: $dropped of ${sorted.items.size}")
        return Prepared(
            items = kept,
            droppedByCap = dropped,
            orderSource = sorted.source,
            notes = notes,
        )
    }
}
