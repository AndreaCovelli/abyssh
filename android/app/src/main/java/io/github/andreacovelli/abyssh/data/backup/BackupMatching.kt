package io.github.andreacovelli.abyssh.data.backup

/**
 * Grows [match], which gives each left index its right index or -1, to a largest matching
 * along [edges], the right indexes each left one may take. A left index matched before
 * stays matched, though perhaps to another right one.
 */
internal fun growMatching(match: IntArray, rightCount: Int, edges: List<List<Int>>) {
    val leftOf = IntArray(rightCount) { -1 }
    match.forEachIndexed { left, right -> if (right >= 0) leftOf[right] = left }

    fun augment(left: Int, seen: BooleanArray): Boolean {
        for (right in edges[left]) {
            if (seen[right]) continue
            seen[right] = true
            if (leftOf[right] < 0 || augment(leftOf[right], seen)) {
                match[left] = right
                leftOf[right] = left
                return true
            }
        }
        return false
    }
    match.indices.filter { match[it] < 0 }.forEach { augment(it, BooleanArray(rightCount)) }
}

/**
 * A column for each row of [weights], none taken twice, that makes the total weight the
 * largest it can be; -1 for rows left over when there are fewer columns than rows.
 */
internal fun maxWeightAssignment(weights: List<LongArray>): IntArray {
    val rows = weights.size
    val columns = weights.firstOrNull()?.size ?: 0
    if (rows == 0 || columns == 0) return IntArray(rows) { -1 }
    if (rows > columns) {
        val byColumn = Hungarian(List(columns) { column -> LongArray(rows) { row -> weights[row][column] } }).solve()
        val byRow = IntArray(rows) { -1 }
        byColumn.forEachIndexed { column, row -> byRow[row] = column }
        return byRow
    }
    return Hungarian(weights).solve()
}

/**
 * The Hungarian method on a matrix with no more rows than columns, as a minimum-cost
 * assignment of the negated weights.
 */
private class Hungarian(private val weights: List<LongArray>) {
    private val rows = weights.size
    private val columns = weights[0].size

    // Index 0 is a sentinel; row and column i are at index i + 1.
    private val rowPotential = LongArray(rows + 1)
    private val columnPotential = LongArray(columns + 1)
    private val rowOfColumn = IntArray(columns + 1)
    private val previousColumn = IntArray(columns + 1)

    fun solve(): IntArray {
        for (row in 1..rows) addRow(row)
        val result = IntArray(rows) { -1 }
        for (column in 1..columns) {
            if (rowOfColumn[column] != 0) result[rowOfColumn[column] - 1] = column - 1
        }
        return result
    }

    private fun cost(row: Int, column: Int): Long =
        -weights[row - 1][column - 1] - rowPotential[row] - columnPotential[column]

    // Finds the cheapest augmenting path from [row], then flips it.
    private fun addRow(row: Int) {
        rowOfColumn[0] = row
        val slack = LongArray(columns + 1) { INFINITY }
        val visited = BooleanArray(columns + 1)
        var column = 0
        do {
            visited[column] = true
            val current = rowOfColumn[column]
            var delta = INFINITY
            var next = 0
            for (candidate in 1..columns) {
                if (visited[candidate]) continue
                val reduced = cost(current, candidate)
                if (reduced < slack[candidate]) {
                    slack[candidate] = reduced
                    previousColumn[candidate] = column
                }
                if (slack[candidate] < delta) {
                    delta = slack[candidate]
                    next = candidate
                }
            }
            for (each in 0..columns) {
                if (visited[each]) {
                    rowPotential[rowOfColumn[each]] += delta
                    columnPotential[each] -= delta
                } else {
                    slack[each] -= delta
                }
            }
            column = next
        } while (rowOfColumn[column] != 0)
        while (column != 0) {
            val previous = previousColumn[column]
            rowOfColumn[column] = rowOfColumn[previous]
            column = previous
        }
    }

    private companion object {
        const val INFINITY = Long.MAX_VALUE / 4
    }
}
