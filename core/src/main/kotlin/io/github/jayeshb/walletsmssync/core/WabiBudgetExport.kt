package io.github.jayeshb.walletsmssync.core

import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import java.time.Instant
import java.time.ZoneId

/**
 * One stored transaction as handed to the Wabi budget exporter. The app layer supplies
 * decoded Room rows; this type deliberately carries no raw SMS body, token or account number.
 */
data class WabiExportInput(
    val localId: String,
    val remoteId: String?,
    val fingerprint: String,
    val transaction: Transaction,
    val status: String,
    val categoryName: String?,
    val description: String?
)

data class WabiSkipped(val id: String, val reason: String)

data class WabiBudgetExportResult(
    val exportedAt: String,
    val transactions: List<JsonObject>,
    val skipped: List<WabiSkipped>
) {
    fun toJson(): String {
        val envelope = JsonObject().apply {
            addProperty("format", WabiBudgetExport.FORMAT)
            addProperty("version", WabiBudgetExport.VERSION)
            addProperty("currency", "INR")
            addProperty("exportedAt", exportedAt)
            add("transactions", JsonArray().apply { transactions.forEach { add(it) } })
            add("skipped", JsonArray().apply {
                skipped.forEach { add(JsonObject().apply { addProperty("id", it.id); addProperty("reason", it.reason) }) }
            })
        }
        return GsonBuilder().setPrettyPrinting().create().toJson(envelope)
    }

    fun toCsv(): String {
        fun field(o: JsonObject, key: String): String {
            val v = o.get(key) ?: return ""
            return if (v.isJsonNull) "" else v.asString
        }
        fun esc(value: String): String =
            if (value.any { it in ",\"\n\r" }) "\"" + value.replace("\"", "\"\"") + "\"" else value
        val header = listOf("id", "date", "amountMinor", "amount", "currency", "kind", "merchant", "category", "description", "accountKey", "status", "remoteId", "countAsSpending")
        val lines = mutableListOf(header.joinToString(","))
        transactions.forEach { row ->
            lines += listOf(
                esc(field(row, "id")), esc(field(row, "date")), esc(field(row, "amountMinor")), esc(field(row, "amount")),
                esc(field(row, "currency")), esc(field(row, "kind")), esc(field(row, "merchant")), esc(field(row, "category")),
                esc(field(row, "description")), esc(field(row, "accountKey")), esc(field(row, "status")),
                esc(field(row, "remoteId")), esc(field(row, "countAsSpending"))
            ).joinToString(",")
        }
        return lines.joinToString("\n") + "\n"
    }
}

/**
 * Builds the shareable budget export consumed by the Monthly Budget thread (Wabi Spending widget).
 *
 * Only approved items (QUEUED or SYNCED) are exported; REVIEW/UNCERTAIN items a person has not
 * approved, IGNORED and LINKED evidence rows never leave the phone through this path. Amounts are
 * absolute paise (`amountMinor`) alongside the normalized rupee string. Ids are stable across
 * exports (Wallet remote id first, then the local SMS fingerprint, then the local row id), so the
 * same transaction exported twice merges instead of duplicating. Account identifiers are emitted
 * only in the already-redacted BANK:CARD:last4 / BANK:ACCOUNT:last4 form.
 */
object WabiBudgetExport {
    const val FORMAT = "wallet-sms-sync-wabi-export"
    const val VERSION = 1
    private val approvedStatuses = setOf("QUEUED", "SYNCED")
    private val accountKeyPattern = Regex("^[A-Z][A-Z0-9]{1,23}:(?:CARD|ACCOUNT):[0-9]{4}$")

    private fun clean(value: String?): String? =
        value?.replace(Regex("[\\p{Cntrl}\\s]+"), " ")?.trim()?.take(120)?.takeIf { it.isNotEmpty() }

    private fun safeAccountKey(value: String?): String? =
        value?.takeIf { accountKeyPattern.matches(it) }

    fun build(inputs: List<WabiExportInput>, zone: ZoneId, exportedAt: Instant): WabiBudgetExportResult {
        val skipped = mutableListOf<WabiSkipped>()
        data class Row(val instant: Instant, val id: String, val json: JsonObject)
        val rows = mutableListOf<Row>()
        val seenIds = mutableSetOf<String>()
        inputs.forEach { input ->
            val t = input.transaction
            val baseId = input.remoteId?.takeIf { it.isNotBlank() }
                ?: input.fingerprint.takeIf { it.isNotBlank() }
                ?: input.localId
            val id = "wss-$baseId"
            fun skip(reason: String) { skipped += WabiSkipped(id, reason) }
            if (input.status !in approvedStatuses) return@forEach skip("STATUS_NOT_APPROVED")
            if (t.kind == Kind.UNKNOWN) return@forEach skip("UNKNOWN_KIND")
            if (!t.currency.equals("INR", ignoreCase = true)) return@forEach skip("NON_INR_CURRENCY")
            val rawAmount = t.amount
            val amount = rawAmount?.toBigDecimalOrNull()
            if (amount == null) return@forEach skip(if (rawAmount == null) "MISSING_AMOUNT" else "INVALID_AMOUNT")
            val stripped = amount.stripTrailingZeros()
            if (amount.signum() <= 0 || stripped.scale() > 2) return@forEach skip("INVALID_AMOUNT")
            val amountMinor = try {
                stripped.movePointRight(2).longValueExact()
            } catch (_: ArithmeticException) {
                return@forEach skip("INVALID_AMOUNT")
            }
            val instant = runCatching { Instant.parse(t.occurredAt) }.getOrNull()
                ?: return@forEach skip("INVALID_TIMESTAMP")
            if (!seenIds.add(id)) return@forEach skip("DUPLICATE_ID")
            val description = clean(input.description)
            val merchant = clean(t.merchant) ?: description ?: "Unknown"
            val row = JsonObject().apply {
                addProperty("id", id)
                addProperty("date", instant.atZone(zone).toLocalDate().toString())
                addProperty("occurredAt", instant.toString())
                addProperty("amountMinor", amountMinor)
                addProperty("amount", stripped.toPlainString())
                addProperty("currency", "INR")
                addProperty("kind", t.kind.name)
                addProperty("merchant", merchant)
                addProperty("category", clean(input.categoryName) ?: "Uncategorized")
                if (description != null) addProperty("description", description)
                safeAccountKey(t.accountKey)?.let { addProperty("accountKey", it) }
                safeAccountKey(t.fromKey)?.let { addProperty("fromKey", it) }
                safeAccountKey(t.toKey)?.let { addProperty("toKey", it) }
                addProperty("status", input.status)
                input.remoteId?.takeIf { it.isNotBlank() }?.let { addProperty("remoteId", it) }
                addProperty("countAsSpending", t.kind == Kind.EXPENSE)
            }
            rows += Row(instant, id, row)
        }
        rows.sortWith(compareBy<Row> { it.instant }.thenBy { it.id })
        return WabiBudgetExportResult(exportedAt.toString(), rows.map { it.json }, skipped)
    }
}
