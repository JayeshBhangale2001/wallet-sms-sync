package io.github.jayeshb.walletsmssync

import io.github.jayeshb.walletsmssync.core.Json
import io.github.jayeshb.walletsmssync.core.WabiBudgetExport
import io.github.jayeshb.walletsmssync.core.WabiBudgetExportResult
import io.github.jayeshb.walletsmssync.core.WabiExportInput
import java.time.Instant
import java.time.ZoneId

/**
 * App-layer glue for the Wabi budget export: maps stored Room rows (amounts are already
 * reviewed/approved there) into the pure core exporter. Wallet sync itself is untouched.
 */
internal object WabiExporter {
    suspend fun build(
        db: AppDatabase,
        zone: ZoneId = ZoneId.systemDefault(),
        exportedAt: Instant = Instant.now()
    ): WabiBudgetExportResult {
        val store = db.store()
        val categoryNames = store.catalog("categories").associate { it.id to it.name }
        val inputs = store.entries().map { entry ->
            WabiExportInput(
                localId = entry.id,
                remoteId = entry.remoteId,
                fingerprint = entry.fingerprint,
                transaction = Json.decode(entry.parsed),
                status = entry.status,
                categoryName = entry.categoryId?.let { categoryNames[it] },
                // SMS titles can contain sender-provided text; keep the export limited to
                // reviewed transaction fields and never copy SMS-derived free text out.
                description = null
            )
        }
        return WabiBudgetExport.build(inputs, zone, exportedAt)
    }
}
