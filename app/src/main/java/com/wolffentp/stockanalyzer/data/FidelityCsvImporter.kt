package com.wolffentp.stockanalyzer.data

import kotlin.math.abs

data class FidelityHoldingEstimate(val symbol: String, val quantity: Double, val averageCost: Double?)
data class FidelityImportResult(val holdings: List<FidelityHoldingEstimate>, val positionCount: Int)

const val FIDELITY_CSV_SOURCE = "Fidelity CSV"

object FidelityCsvImporter {
    fun import(csv: String): FidelityImportResult {
        val rows = parseRows(csv)
        require(rows.isNotEmpty()) { "The Fidelity CSV is empty." }
        val headerIndex = rows.indexOfFirst(::isFidelityHeader)
        require(headerIndex >= 0) { "The selected file is not a Fidelity positions CSV." }
        val columns = rows[headerIndex].map(::normalizeHeader).withIndex().associate { it.value to it.index }
        val positions = rows.drop(headerIndex + 1).mapNotNull { row ->
            val symbol = row.value(columns, SYMBOL).trim().uppercase()
            val quantity = row.value(columns, QUANTITY).numberOrNull()
            if (!SYMBOL_PATTERN.matches(symbol) || symbol.contains('*') || quantity == null || quantity <= 0.0) return@mapNotNull null
            Position(symbol, quantity, row.value(columns, COST_BASIS_TOTAL).numberOrNull()?.let(::abs))
        }
        val holdings = positions.groupBy(Position::symbol).map { (symbol, matching) ->
            val quantity = matching.sumOf(Position::quantity)
            val completeBasis = matching.all { it.costBasis != null }
            FidelityHoldingEstimate(
                symbol,
                quantity,
                matching.sumOf { it.costBasis ?: 0.0 }.takeIf { completeBasis }?.div(quantity),
            )
        }.sortedBy(FidelityHoldingEstimate::symbol)
        return FidelityImportResult(holdings, positions.size)
    }

    private fun isFidelityHeader(row: List<String>): Boolean {
        val columns = row.map(::normalizeHeader).toSet()
        return REQUIRED_COLUMNS.all(columns::contains) && FIDELITY_MARKER_COLUMNS.any(columns::contains)
    }

    private fun normalizeHeader(value: String): String {
        val normalized = value.trim()
            .removePrefix("\uFEFF")
            .lowercase()
            .replace(Regex("[^a-z0-9]+"), " ")
            .trim()
        return HEADER_ALIASES[normalized] ?: normalized
    }

    private fun parseRows(csv: String): List<List<String>> {
        val rows = mutableListOf<List<String>>()
        val row = mutableListOf<String>()
        val field = StringBuilder()
        var quoted = false
        var index = 0
        while (index < csv.length) {
            val character = csv[index]
            when {
                quoted && character == '"' && index + 1 < csv.length && csv[index + 1] == '"' -> {
                    field.append('"')
                    index++
                }
                character == '"' -> quoted = !quoted
                !quoted && character == ',' -> { row += field.toString(); field.clear() }
                !quoted && (character == '\r' || character == '\n') -> {
                    if (character == '\r' && index + 1 < csv.length && csv[index + 1] == '\n') index++
                    row += field.toString()
                    field.clear()
                    if (row.any(String::isNotBlank)) rows += row.toList()
                    row.clear()
                }
                else -> field.append(character)
            }
            index++
        }
        if (field.isNotEmpty() || row.isNotEmpty()) {
            row += field.toString()
            if (row.any(String::isNotBlank)) rows += row.toList()
        }
        require(!quoted) { "The Fidelity CSV contains an unterminated quoted value." }
        return rows
    }

    private fun List<String>.value(columns: Map<String, Int>, name: String): String =
        columns[name]?.let { getOrNull(it) }.orEmpty()

    private fun String.numberOrNull(): Double? {
        val trimmed = trim()
        if (trimmed.isBlank()) return null
        val negative = trimmed.startsWith("(") && trimmed.endsWith(")")
        val content = if (negative) trimmed.substring(1, trimmed.length - 1) else trimmed
        val cleaned = content.replace("$", "")
            .replace(",", "")
            .replace("+", "")
        val number = cleaned.toDoubleOrNull()?.takeIf(Double::isFinite) ?: return null
        return if (negative) -number else number
    }

    private data class Position(val symbol: String, val quantity: Double, val costBasis: Double?)

    private const val SYMBOL = "symbol"
    private const val QUANTITY = "quantity"
    private const val COST_BASIS_TOTAL = "cost basis total"
    private val REQUIRED_COLUMNS = setOf(SYMBOL, QUANTITY)
    private val FIDELITY_MARKER_COLUMNS = setOf(COST_BASIS_TOTAL, "average cost basis", "last price", "current value", "description", "type")
    private val HEADER_ALIASES = mapOf(
        "basis" to COST_BASIS_TOTAL,
        "cost basis" to COST_BASIS_TOTAL,
        "cost basis total" to COST_BASIS_TOTAL,
        "total cost basis" to COST_BASIS_TOTAL,
        "average cost" to "average cost basis",
        "avg cost" to "average cost basis",
        "shares" to QUANTITY,
    )
    private val SYMBOL_PATTERN = Regex("^[A-Z0-9.-]{1,15}$")
}