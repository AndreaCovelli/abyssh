package io.github.andreacovelli.abyssh.data.backup

import java.util.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupMatchingTest {
    @Test
    fun `growing a matching keeps its matched rows and reaches the largest size`() {
        // Row 0 starts on column 0, which row 1 needs; row 0 moves to column 1.
        val match = intArrayOf(0, -1)

        growMatching(match, rightCount = 2, edges = listOf(listOf(0, 1), listOf(0)))

        assertArrayEquals(intArrayOf(1, 0), match)
    }

    @Test
    fun `a row with no free column stays unmatched`() {
        val match = intArrayOf(-1, -1)

        growMatching(match, rightCount = 1, edges = listOf(listOf(0), listOf(0)))

        assertArrayEquals(intArrayOf(0, -1), match)
    }

    @Test
    fun `the assignment takes the largest total, where taking the largest weight first doesn't`() {
        val weights = listOf(longArrayOf(2, 2), longArrayOf(1, 0))

        assertArrayEquals(intArrayOf(1, 0), maxWeightAssignment(weights))
    }

    @Test
    fun `with more rows than columns the lightest rows are left over`() {
        val weights = listOf(longArrayOf(1), longArrayOf(5), longArrayOf(3))

        assertArrayEquals(intArrayOf(-1, 0, -1), maxWeightAssignment(weights))
    }

    @Test
    fun `the assignment matches brute force on small matrices`() {
        val random = Random(7)
        repeat(200) {
            val rows = 1 + random.nextInt(4)
            val columns = rows + random.nextInt(3)
            val weights = List(rows) { LongArray(columns) { random.nextInt(10).toLong() } }

            val assignment = maxWeightAssignment(weights)

            assertTrue(assignment.toSet().size == rows && assignment.all { it in 0 until columns })
            val total = assignment.withIndex().sumOf { (row, column) -> weights[row][column] }
            assertEquals(bestTotal(weights, 0, BooleanArray(columns)), total)
        }
    }

    private fun bestTotal(weights: List<LongArray>, row: Int, used: BooleanArray): Long {
        if (row == weights.size) return 0
        return used.indices.filterNot { used[it] }.maxOf { column ->
            used[column] = true
            val total = weights[row][column] + bestTotal(weights, row + 1, used)
            used[column] = false
            total
        }
    }
}
