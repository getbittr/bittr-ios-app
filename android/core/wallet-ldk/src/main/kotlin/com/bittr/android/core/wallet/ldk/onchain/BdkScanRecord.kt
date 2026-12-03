package com.bittr.android.core.wallet.ldk.onchain

/**
 * What the stored BDK wallet's scans are worth across launches — iOS's
 * `lastBdkFullScan` and `bdkRebuildRequested` cache keys (`BDKManager.swift`, PR #99).
 *
 * A full scan stands until the user asks for another one by pulling to refresh. A
 * launch that finds one stored for its database light syncs
 * the loaded wallet instead of scanning it again.
 *
 * The implementation is `CachedBdkScanRecord`, in `cache/`.
 */
interface BdkScanRecord {

    /** `hasStoredFullScan`: a full scan of the database on disk was recorded. */
    val hasStoredFullScan: Boolean

    /** When the database on disk was created, in whole seconds, or null when there is none. */
    val databaseCreatedAt: Long?

    /**
     * `storeFullScanCompletion(ofDatabaseCreatedAt:)`. Only after the scan has persisted, and
     * only kept when the scanned database is still the one on disk.
     */
    fun storeFullScanCompletion(scannedDatabaseCreatedAt: Long?)

    /** `clearFullScanCompletion()`. The next launch scans again. */
    fun clearFullScanCompletion()

    /** `bdkRebuildIsRequested`: the next start builds the wallet from an empty database. */
    val rebuildRequested: Boolean

    /**
     * The stored half of `markBdkNeedsRebuild()`. Remembers the request, so the next
     * launch still rebuilds the wallet if this session doesn't, and forgets the last
     * full scan, so the next launch still scans if this one doesn't finish.
     */
    fun requestRebuild()

    /** `clearBdkRebuildRequest()`. The wallet has been built from scratch. */
    fun clearRebuildRequest()
}
