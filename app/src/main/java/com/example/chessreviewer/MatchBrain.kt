package com.example.chessreviewer

import kotlin.math.abs

class MatchBrain(private val maxHistory: Int = 30) {

    data class CaptureEntry(
        val index: Int,
        val placement: String,
        val inferredMove: String?,
        val blackToMoveAfter: Boolean,
        val bestMove: String?,
        val evalSummary: String?
    )

    private val entries = ArrayDeque<CaptureEntry>()
    private var previousPlacement: String? = null

    val size: Int get() = entries.size

    fun clear() {
        entries.clear()
        previousPlacement = null
    }

    fun inferMove(prevPlacement: String?, nextPlacement: String): String? {
        if (prevPlacement == null || prevPlacement == nextPlacement) return null
        val prevRows = prevPlacement.split("/")
        val nextRows = nextPlacement.split("/")
        if (prevRows.size != 8 || nextRows.size != 8) return null

        val prevBoard = expandPlacement(prevRows)
        val nextBoard = expandPlacement(nextRows)
        if (prevBoard.size != 64 || nextBoard.size != 64) return null

        val disappeared = mutableListOf<Int>()
        val appeared = mutableListOf<Int>()

        for (i in 0 until 64) {
            val before = prevBoard[i]
            val after = nextBoard[i]
            if (before != after) {
                if (before != '.' && (after == '.' || after.isUpperCase() != before.isUpperCase())) {
                    disappeared.add(i)
                }
                if (after != '.' && after != before) {
                    appeared.add(i)
                }
            }
        }

        if (disappeared.isEmpty() || appeared.isEmpty()) return null
        val fromIdx = disappeared.minByOrNull { idx ->
            val rank = idx / 8
            val file = idx % 8
            abs(rank - 3) + abs(file - 3)
        } ?: return null
        val toIdx = appeared.firstOrNull { it != fromIdx } ?: appeared.first()

        return "${indexToSquare(fromIdx)}→${indexToSquare(toIdx)}"
    }

    fun recordCapture(
        placement: String,
        blackToMove: Boolean,
        bestMove: String?,
        evalSummary: String?
    ): CaptureEntry {
        val move = inferMove(previousPlacement, placement)
        val entry = CaptureEntry(
            index = entries.size + 1,
            placement = placement,
            inferredMove = move,
            blackToMoveAfter = blackToMove,
            bestMove = bestMove,
            evalSummary = evalSummary
        )
        if (entries.size >= maxHistory) {
            entries.removeFirst()
        }
        entries.addLast(entry)
        previousPlacement = placement
        return entry
    }

    fun latestSummary(): String {
        val last = entries.lastOrNull() ?: return "Brain: empty"
        val moveText = last.inferredMove?.let { " ($it)" } ?: ""
        return "Brain #${last.index}$moveText • ${entries.size} saved"
    }

    private fun expandPlacement(rows: List<String>): CharArray {
        val out = CharArray(64) { '.' }
        for (r in 0 until 8) {
            var c = 0
            for (ch in rows[r]) {
                if (ch in '1'..'8') {
                    c += ch - '0'
                } else if (c in 0..7) {
                    out[r * 8 + c] = ch
                    c++
                }
            }
        }
        return out
    }

    private fun indexToSquare(idx: Int): String {
        val rank = idx / 8
        val file = idx % 8
        val fileChar = ('a'.code + file).toChar()
        val rankChar = ('8'.code - rank).toChar()
        return "$fileChar$rankChar"
    }
}
