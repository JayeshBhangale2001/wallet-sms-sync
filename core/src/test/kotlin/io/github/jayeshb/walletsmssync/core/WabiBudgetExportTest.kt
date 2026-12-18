package io.github.jayeshb.walletsmssync.core

import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class WabiBudgetExportTest {
    private val zone = ZoneId.of("Asia/Kolkata")
    private val exportedAt = Instant.parse("2026-12-18T00:00:00Z")
    private fun tx(
        kind: Kind = Kind.EXPENSE, amount: String? = "250.75", merchant: String? = "Demo Shop",
        occurredAt: String = "2026-11-05T18:30:00Z", accountKey: String? = "ACME:ACCOUNT:9012", currency: String = "INR"
    ) = Transaction(kind, amount, currency = currency, accountKey = accountKey, merchant = merchant,
        occurredAt = occurredAt, precision = Precision.DATE)
    private fun input(
        localId: String = "local-1", remoteId: String? = "remote-1", fingerprint: String = "fp-$localId",
        transaction: Transaction = tx(), status: String = "SYNCED", categoryName: String? = "Food", description: String? = null
    ) = WabiExportInput(localId, remoteId, fingerprint, transaction, status, categoryName, description)
    private fun build(vararg inputs: WabiExportInput) = WabiBudgetExport.build(inputs.toList(), zone, exportedAt)

    @Test fun `approved expense maps to paise with stable id and local date`() {
        val result = build(input(description = "AD-ACME"))
        assertEquals(1, result.transactions.size); assertTrue(result.skipped.isEmpty())
        val row = result.transactions.single()
        assertEquals("wss-remote-1", row.get("id").asString)
        assertEquals("2026-11-06", row.get("date").asString) // 2026-11-05T18:30Z is 06 Nov in Asia/Kolkata
        assertEquals(25075L, row.get("amountMinor").asLong)
        assertEquals("250.75", row.get("amount").asString)
        assertEquals("EXPENSE", row.get("kind").asString)
        assertEquals("Demo Shop", row.get("merchant").asString)
        assertEquals("Food", row.get("category").asString)
        assertEquals("ACME:ACCOUNT:9012", row.get("accountKey").asString)
        assertEquals("remote-1", row.get("remoteId").asString)
        assertTrue(row.get("countAsSpending").asBoolean)
    }
    @Test fun `income and transfers are exported without counting as spending`() {
        val result = build(
            input(localId = "a", remoteId = "r-income", transaction = tx(kind = Kind.INCOME, amount = "1000")),
            input(localId = "b", remoteId = "r-transfer", transaction = tx(kind = Kind.TRANSFER, amount = "10.00"))
        )
        assertEquals(2, result.transactions.size)
        assertTrue(result.transactions.none { it.get("countAsSpending").asBoolean })
        assertEquals(setOf("INCOME", "TRANSFER"), result.transactions.map { it.get("kind").asString }.toSet())
    }
    @Test fun `only approved statuses are exported`() {
        val inputs = listOf("REVIEW", "UNCERTAIN", "IGNORED", "LINKED", "SENDING")
            .mapIndexed { i, status -> input(localId = "s$i", remoteId = "r$i", status = status) }
            .toTypedArray()
        val result = build(*inputs)
        assertTrue(result.transactions.isEmpty())
        assertEquals(5, result.skipped.size)
        assertTrue(result.skipped.all { it.reason == "STATUS_NOT_APPROVED" })
    }
    @Test fun `invalid rows are skipped with reasons instead of guessed`() {
        val result = build(
            input(localId = "a", remoteId = "r-unknown", transaction = tx(kind = Kind.UNKNOWN, amount = null)),
            input(localId = "b", remoteId = "r-missing", transaction = tx(amount = null)),
            input(localId = "c", remoteId = "r-scale", transaction = tx(amount = "12.345")),
            input(localId = "d", remoteId = "r-zero", transaction = tx(amount = "0.00")),
            input(localId = "e", remoteId = "r-usd", transaction = tx(currency = "USD")),
            input(localId = "f", remoteId = "r-date", transaction = tx(occurredAt = "not-a-date"))
        )
        assertTrue(result.transactions.isEmpty())
        assertEquals(
            listOf("UNKNOWN_KIND", "MISSING_AMOUNT", "INVALID_AMOUNT", "INVALID_AMOUNT", "NON_INR_CURRENCY", "INVALID_TIMESTAMP"),
            result.skipped.map { it.reason })
    }
    @Test fun `trailing zeros normalize and duplicate ids export once`() {
        val first = input(localId = "a", remoteId = "r-dup", transaction = tx(amount = "250.700"))
        val second = input(localId = "b", remoteId = "r-dup", transaction = tx(amount = "999.99"))
        val result = build(first, second)
        assertEquals(1, result.transactions.size)
        assertEquals(25070L, result.transactions.single().get("amountMinor").asLong)
        assertEquals("250.7", result.transactions.single().get("amount").asString)
        assertEquals(listOf("DUPLICATE_ID"), result.skipped.map { it.reason })
    }
    @Test fun `id falls back to fingerprint then local id and full account numbers are dropped`() {
        val byFingerprint = build(input(localId = "a", remoteId = null, fingerprint = "fp-123"))
        assertEquals("wss-fp-123", byFingerprint.transactions.single().get("id").asString)
        val byLocal = build(input(localId = "local-9", remoteId = null, fingerprint = ""))
        assertEquals("wss-local-9", byLocal.transactions.single().get("id").asString)
        val unsafe = build(input(transaction = tx(accountKey = "ACME:ACCOUNT:12345678")))
        assertNull(unsafe.transactions.single().get("accountKey"))
        val lowercase = build(input(transaction = tx(accountKey = "acme:account:9012")))
        assertNull(lowercase.transactions.single().get("accountKey"))
    }
    @Test fun `merchant and category fall back safely and rows sort by instant`() {
        val later = input(localId = "a", remoteId = "r-late", transaction = tx(merchant = null, occurredAt = "2026-11-07T00:00:00Z"), categoryName = null, description = "AD-ACME")
        val earlier = input(localId = "b", remoteId = "r-early", transaction = tx(merchant = null, occurredAt = "2026-11-06T00:00:00Z"), categoryName = null)
        val result = build(later, earlier)
        assertEquals(listOf("wss-r-early", "wss-r-late"), result.transactions.map { it.get("id").asString })
        assertEquals("Unknown", result.transactions.first().get("merchant").asString)
        assertEquals("Uncategorized", result.transactions.first().get("category").asString)
        assertEquals("AD-ACME", result.transactions.last().get("merchant").asString)
    }
    @Test fun `json envelope and csv escaping`() {
        val result = build(input(transaction = tx(merchant = "Demo, \"Shop\"")))
        val json = result.toJson()
        assertTrue(json.contains("\"format\": \"wallet-sms-sync-wabi-export\""))
        assertTrue(json.contains("\"version\": 1"))
        assertTrue(json.contains("\"currency\": \"INR\""))
        val csv = result.toCsv().trimEnd('\n').lines()
        assertEquals("id,date,amountMinor,amount,currency,kind,merchant,category,description,accountKey,status,remoteId,countAsSpending", csv[0])
        assertTrue(csv[1].contains("wss-remote-1,2026-11-06,25075,250.75,INR,EXPENSE,"))
        assertTrue(csv[1].contains("\"Demo, \"\"Shop\"\"\""))
        assertTrue(csv[1].endsWith("true"))
    }
}
