//
//  BDKManager.swift
//  bittr
//
//  Created by Tom Melters on 2/6/26.
//

import Foundation
import BitcoinDevKit

struct OnchainDrainPreview {
    let sendableSats:UInt64
    let feeSats:UInt64
    let vsize:UInt64
}

enum LightSyncOutcome {
    case synced
    case skippedForFullScan
    case skippedForLightSync
    case failed
}

struct LightSyncClaim {
    let id = UUID()
    let startedAt = Date()
    
    // The previous light sync held the claim for too long, so its Electrum connection may be stuck.
    let replacesHungSync:Bool
}

final class BdkScanState {
    
    private let lock = NSLock()
    private var _isScanning = false
    private var _hasBeenScanned = false
    private var _timedOut = false
    private var _wasInterrupted = false
    private var generation = 0
    private var _lightSync:LightSyncClaim?
    private var abandonedLightSyncs = 0
    private var walletResets = 0
    private var waiters = [(Bool) -> Void]()
    
    var isScanning: Bool {
        // A full scan is running right now.
        lock.lock()
        defer { lock.unlock() }
        return _isScanning
    }
    
    var hasBeenScanned: Bool {
        // A full scan has finished at least once since launch.
        lock.lock()
        defer { lock.unlock() }
        return _hasBeenScanned
    }
    
    var timedOut: Bool {
        // The last scan was given up on by its watchdog.
        lock.lock()
        defer { lock.unlock() }
        return _timedOut
    }
    
    func claim(withWaiter waiter: @escaping (_ scanned: Bool, _ waitedOnThisWalletsScan: Bool) -> Void) -> Int? {
        // Queues the waiter, and returns a scan number when no scan is running yet.
        lock.lock()
        defer { lock.unlock() }
        
        let joinedRunningScan = _isScanning
        let resetsWhenQueued = walletResets
        waiters += [{ scanned in
            waiter(scanned, joinedRunningScan && self.hasNotBeenReset(since: resetsWhenQueued))
        }]
        guard !joinedRunningScan else { return nil }
        _isScanning = true
        _timedOut = false
        _wasInterrupted = false
        generation += 1
        return generation
    }
    
    private func hasNotBeenReset(since resets: Int) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        return walletResets == resets
    }
    
    func isCurrent(_ scan: Int) -> Bool {
        // The scan still holds the claim.
        lock.lock()
        defer { lock.unlock() }
        return _isScanning && generation == scan
    }
    
    func end(_ scan: Int, scanned: Bool) {
        // Releases the claim and hands the outcome to whoever was waiting on it.
        lock.lock()
        guard _isScanning, generation == scan else {
            // A scan that was given up on doesn't speak for the current one.
            lock.unlock()
            return
        }
        _isScanning = false
        _wasInterrupted = false
        if scanned {
            _hasBeenScanned = true
            
            // The connection works again, so light syncs stuck behind hung ones can start over.
            releaseStuckLightSyncHoldingLock()
        }
        let waiting = waiters
        waiters.removeAll()
        lock.unlock()
        
        guard !waiting.isEmpty else { return }
        DispatchQueue.main.async { waiting.forEach { $0(scanned) } }
    }

    // How long a light sync may hold its claim before it counts as hung.
    static let lightSyncClaimLimit:TimeInterval = 120
    
    func claimLightSync() -> LightSyncClaim? {
        // Claims the right to run a light sync, taking over from one that has hung.
        lock.lock()
        defer { lock.unlock() }
        
        if let current = _lightSync, Date().timeIntervalSince(current.startedAt) < BdkScanState.lightSyncClaimLimit {
            return nil
        }
        if _lightSync != nil {
            // Electrum has no read timeout, so a taken-over sync that hasn't returned still blocks a thread.
            guard abandonedLightSyncs == 0 else { return nil }
            abandonedLightSyncs += 1
        }
        let claim = LightSyncClaim(replacesHungSync: _lightSync != nil)
        _lightSync = claim
        return claim
    }
    
    var lightSyncIsStuck: Bool {
        lock.lock()
        defer { lock.unlock() }
        return lightSyncIsStuckHoldingLock
    }
    
    var lightSyncIsRunning: Bool {
        lock.lock()
        defer { lock.unlock() }
        guard let current = _lightSync else { return false }
        return Date().timeIntervalSince(current.startedAt) < BdkScanState.lightSyncClaimLimit
    }
    
    func releaseStuckLightSync() {
        lock.lock()
        defer { lock.unlock() }
        releaseStuckLightSyncHoldingLock()
    }
    
    private var lightSyncIsStuckHoldingLock: Bool {
        // A hung light sync holds the claim, and can't be taken over while an earlier taken-over one is still blocked.
        guard let current = _lightSync else { return false }
        return abandonedLightSyncs > 0 && Date().timeIntervalSince(current.startedAt) >= BdkScanState.lightSyncClaimLimit
    }
    
    private func releaseStuckLightSyncHoldingLock() {
        // Lets light syncs start again, and counts the stuck one's thread as still blocked.
        guard lightSyncIsStuckHoldingLock else { return }
        _lightSync = nil
        abandonedLightSyncs += 1
    }
    
    func endLightSync(_ claim:LightSyncClaim) {
        // Releases the claim, unless a newer light sync has taken it over.
        lock.lock()
        defer { lock.unlock() }
        guard _lightSync?.id == claim.id else {
            // A taken-over light sync has returned at last.
            if abandonedLightSyncs > 0 { abandonedLightSyncs -= 1 }
            return
        }
        _lightSync = nil
    }
    
    func markPreviouslyScanned() {
        lock.lock()
        defer { lock.unlock() }
        _hasBeenScanned = true
    }
    
    func markNeedsFullScan() {
        lock.lock()
        defer { lock.unlock() }
        _hasBeenScanned = false
    }
    
    func abandonTimedOut(_ scan: Int) -> Bool {
        // The watchdog gives up on the scan and fails everyone waiting on it.
        lock.lock()
        guard _isScanning, generation == scan else {
            lock.unlock()
            return false
        }
        _isScanning = false
        _timedOut = !_wasInterrupted
        _wasInterrupted = false
        let waiting = waiters
        waiters.removeAll()
        lock.unlock()
        
        if !waiting.isEmpty {
            DispatchQueue.main.async { waiting.forEach { $0(false) } }
        }
        return true
    }
    
    func abandonInterrupted() -> Bool {
        // Gives up on a scan that ran into the background, keeping its waiters for the next one.
        lock.lock()
        defer { lock.unlock() }
        guard _isScanning, _wasInterrupted else { return false }
        _isScanning = false
        _wasInterrupted = false
        return true
    }
    
    func markInterrupted() {
        // The app went to the background mid-scan.
        lock.lock()
        defer { lock.unlock() }
        guard _isScanning else { return }
        _wasInterrupted = true
    }
    
    func clear() {
        // Forgets all of it.
        lock.lock()
        _isScanning = false
        _hasBeenScanned = false
        _timedOut = false
        _wasInterrupted = false
        walletResets += 1
        let waiting = waiters
        waiters.removeAll()
        lock.unlock()

        guard !waiting.isEmpty else { return }
        DispatchQueue.main.async { waiting.forEach { $0(false) } }
    }
}

extension BitcoinManager {
    
    func didStartBDK() -> Bool {
        
        // One start at a time.
        self.bdkStartLock.lock()
        defer { self.bdkStartLock.unlock() }
        
        // Read the seed, which a loaded wallet is checked against too.
        let storedMnemonic:String?
        if self.bdkWallet == nil {
            storedMnemonic = CacheManager.getMnemonic()
        } else {
            do {
                storedMnemonic = try CacheManager.readMnemonic()
            } catch {
                // The seed can't be read right now, so trust the loaded wallet as before.
                return true
            }
        }
        guard let cachedMnemonic = storedMnemonic else {
            // Without a seed, a loaded wallet belongs to nothing.
            if self.bdkWallet != nil {
                self.dropLoadedBdkWallet()
            }
            Log.info("Mnemonic is unavailable. Aborting BDK start.")
            return false
        }

        // Attempt to create a mnemonic object from the provided mnemonic string.
        let mnemonic:BitcoinDevKit.Mnemonic
        do {
            mnemonic = try BitcoinDevKit.Mnemonic.fromString(mnemonic: cachedMnemonic)
        } catch {
            self.handleError(error: error, row: 178)
            return false
        }
        
        // Create a BIP32 extended root key using the mnemonic and a nil password
        let bip32ExtendedRootKey = DescriptorSecretKey(network: EnvironmentConfig.bitcoinDevKitNetwork, mnemonic: mnemonic, password: nil)
        
        // Create a BIP84 external descriptor using the BIP32 extended root key, specifying the keychain as external and the network as testnet
        let bip84ExternalDescriptor = Descriptor.newBip84(secretKey: bip32ExtendedRootKey, keychain: .external, network: EnvironmentConfig.bitcoinDevKitNetwork)
        
        // Get XPUB.
        var xpub:String?
        let descriptor = bip84ExternalDescriptor.description
        let components = descriptor.components(separatedBy: "]")
        if components.count > 1 {
            if let xpubPart = components[1].split(separator: "/").first {
                xpub = String(xpubPart)
            } else {
                Log.info("Error: Could not extract XPUB")
            }
        } else {
            Log.info("Error: Descriptor format not recognized")
        }
        
        // Reuse a loaded wallet only when it was built from this seed.
        if self.bdkWallet != nil {
            // An xpub that can't be read leaves nothing to compare, so trust the loaded wallet as before.
            guard let xpub, xpub != self.xpub else { return true }
            Log.info("The loaded BDK wallet wasn't built from this seed. Will start it again.")
            self.dropLoadedBdkWallet()
        }
        Log.info("Will start blockchain and wallet.")
        if let xpub {
            self.xpub = xpub
        }
        
        // Create a BIP84 internal descriptor using the same BIP32 extended root key, specifying the keychain as internal and the network as testnet
        let bip84InternalDescriptor = Descriptor.newBip84(secretKey: bip32ExtendedRootKey, keychain: .internal, network: EnvironmentConfig.bitcoinDevKitNetwork)
        
        // Open the stored wallet database, or an empty one when the user asked for a rebuild.
        var databaseIsEmpty = self.bdkRebuildIsRequested
        do {
            if databaseIsEmpty {
                Log.info("A BDK rebuild was requested. Will start from an empty database.")
                self.connection = try Connection.recreate()
            } else {
                self.connection = try Connection.open()
            }
        } catch where error.isCorruptDatabase {
            self.handleError(error: error, row: 211)
            
            // A corrupt database holds nothing worth keeping, so start an empty one.
            self.clearFullScanCompletion()
            databaseIsEmpty = true
            do {
                self.connection = try Connection.recreate()
            } catch {
                self.handleError(error: error, row: 214)
                self.clearBdkWalletReferences()
                return false
            }
        } catch {
            // Anything else may pass, so leave the file for the next launch to try again.
            self.handleError(error: error, row: 213)
            self.clearBdkWalletReferences()
            return false
        }
        
        // Build a new wallet in the empty database.
        func didCreateBdkWallet() -> Bool {
            // A new wallet hasn't been scanned yet.
            self.clearFullScanCompletion()
            self.bdkScan.markNeedsFullScan()
            
            do {
                self.bdkWallet = try Wallet(descriptor: bip84ExternalDescriptor, changeDescriptor: bip84InternalDescriptor, network: EnvironmentConfig.bitcoinDevKitNetwork, connection: self.connection!)
                
                // A new wallet has revealed nothing, so reveal the cached address pool again for syncs to watch.
                if let topIndex = CacheManager.getOnchainAddresses().map(\.addressIndex).max() {
                    // Reveal a little beyond the pool too, like manageOnchainAddresses does for channel closures.
                    self.revealAddresses(toIndex: topIndex + 5)
                }
                
                // The wallet has been built from scratch, so a requested rebuild is done.
                self.clearBdkRebuildRequest()
                return true
            } catch {
                self.handleError(error: error, row: 218)
                self.clearBdkWalletReferences()
                return false
            }
        }
        
        if databaseIsEmpty {
            // An empty database holds no wallet to load.
            SentryManager.countMetric("sync.bdk.recreated")
            guard didCreateBdkWallet() else { return false }
        } else {
            do {
                // Check whether a stored BDK wallet is available.
                let loaded = try Wallet.load(descriptor: bip84ExternalDescriptor, changeDescriptor: bip84InternalDescriptor, connection: self.connection!)
                
                // Confirm the stored wallet's network matches this build's network.
                guard loaded.network() == EnvironmentConfig.bitcoinDevKitNetwork else {
                    throw WalletError.storedWalletOnAnotherNetwork
                }
                
                Log.info("Did load the stored BDK wallet.")
                SentryManager.countMetric("sync.bdk.loaded")
                self.bdkWallet = loaded
                
                if self.hasStoredFullScan {
                    Log.info("A full scan is stored. Will light sync rather than scan.")
                    SentryManager.countMetric("sync.bdk.scan.skipped")
                } else {
                    Log.info("No stored full scan is available. Will scan.")
                }
            } catch {
                // Only replace a database that is corrupt, or doesn't hold this wallet.
                let reason:String? = {
                    switch error {
                    case LoadWithPersistError.CouldNotLoad: return "nothing stored"
                    case LoadWithPersistError.InvalidChangeSet: return "stored data did not match"
                    case WalletError.storedWalletOnAnotherNetwork: return "stored on another network"
                    case _ where error.isCorruptDatabase: return "database is corrupt"
                    default: return nil
                    }
                }()
                
                guard let reason else {
                    // A read failure may pass, so keep the file for the next launch to try again.
                    self.handleError(error: error, row: 216)
                    self.clearBdkWalletReferences()
                    return false
                }
                Log.info("No stored BDK wallet to load (\(reason)). Creating one.")
                SentryManager.countMetric("sync.bdk.recreated")
                
                // Release the database before deleting the file underneath it.
                self.connection = nil
                self.clearFullScanCompletion()
                
                do {
                    self.connection = try Connection.recreate()
                } catch {
                    self.handleError(error: error, row: 218)
                    self.clearBdkWalletReferences()
                    return false
                }
                guard didCreateBdkWallet() else { return false }
            }
        }
        
        // Configure and create an Electrum blockchain connection to interact with the Bitcoin network
        do {
            self.electrumClient = try ElectrumClient(url: EnvironmentConfig.electrumURL)
        } catch {
            self.handleError(error: error, row: 228)
            self.clearBdkWalletReferences()
            return false
        }
        
        Log.info("Did initiate wallet and blockchain.")
        SentryManager.countMetric("sync.bdk.success")
        return true
    }
    
    private func clearBdkWalletReferences() {
        // Leave nothing half-built behind after a failed start.
        self.bdkWallet = nil
        self.electrumClient = nil
        self.connection = nil
    }
    
    private func dropLoadedBdkWallet() {
        // Forget the wallet, and what the scan state says about it, so the next one is scanned in full.
        self.clearBdkWalletReferences()
        self.clearBdkScanState()
    }
    
    // MARK: Manage BDK scanning.
    
    var bdkWalletIsScanning: Bool { self.bdkScan.isScanning }
    var bdkLightSyncIsRunning: Bool { self.bdkScan.lightSyncIsRunning }
    var bdkWalletHasBeenScanned: Bool { self.bdkScan.hasBeenScanned }
    var bdkFullScanTimedOut: Bool { self.bdkScan.timedOut }

    func claimBdkScan(withWaiter waiter: @escaping (_ scanned: Bool, _ waitedOnThisWalletsScan: Bool) -> Void) -> Int? {
        return self.bdkScan.claim(withWaiter: waiter)
    }
    func isCurrentBdkScan(_ scan: Int) -> Bool {
        return self.bdkScan.isCurrent(scan)
    }
    func endBdkScan(_ scan: Int, scanned: Bool) {
        self.bdkScan.end(scan, scanned: scanned)
    }
    func abandonTimedOutBdkScan(_ scan: Int) -> Bool {
        guard self.bdkScan.abandonTimedOut(scan) else { return false }
        // The hung scan may still hold the client, so the next scan gets a fresh one.
        self.electrumClient = nil
        return true
    }
    func abandonInterruptedBdkScan() {
        guard self.bdkScan.abandonInterrupted() else { return }
        Log.info("Gave up on a BDK full scan that ran into the background.")
        // The old scan may still hold the client, so the next scan gets a fresh one.
        self.electrumClient = nil
    }
    func markBdkScanInterrupted() {
        self.bdkScan.markInterrupted()
    }
    func clearBdkScanState() {
        self.bdkScan.clear()
    }
    func markBdkNeedsRebuild() {
        self.bdkScan.markNeedsFullScan()
        
        // Remember the request, so the next launch still rebuilds the wallet if this session doesn't.
        CacheStore.set(true, for: CacheKeys.bdkRebuildRequested)
        
        // Forget the last full scan, so the next launch still scans if this one doesn't finish.
        self.clearFullScanCompletion()
    }
    var bdkRebuildIsRequested: Bool {
        return CacheStore.value(for: CacheKeys.bdkRebuildRequested) == true
    }
    func clearBdkRebuildRequest() {
        CacheStore.set(nil, for: CacheKeys.bdkRebuildRequested)
    }
    
    // Throw the loaded BDK wallet away and build it again from an empty database.
    private func didRebuildBdkWallet() -> Bool {
        Log.info("Will rebuild the BDK wallet.")
        
        // A light sync stuck behind hung ones would never give up its claim, so release it before each try.
        func claimLightSyncForRebuild() -> LightSyncClaim? {
            self.bdkScan.releaseStuckLightSync()
            return self.bdkScan.claimLightSync()
        }
        
        // Wait for a running light sync to finish, as it still writes to the stored database.
        let deadline = Date().addingTimeInterval(30)
        var lightSyncClaim = claimLightSyncForRebuild()
        while lightSyncClaim == nil, Date() < deadline {
            Thread.sleep(forTimeInterval: 0.25)
            lightSyncClaim = claimLightSyncForRebuild()
        }
        guard let lightSyncClaim else {
            Log.info("A light sync is still running. Will rebuild the BDK wallet later.")
            return false
        }
        defer { self.bdkScan.endLightSync(lightSyncClaim) }
        
        // Release the loaded wallet, so didStartBDK builds a new one.
        self.bdkStartLock.lock()
        self.bdkWallet = nil
        self.connection = nil
        self.bdkStartLock.unlock()
        
        return self.didStartBDK()
    }
    func markBdkPreviouslyScanned() {
        self.bdkScan.markPreviouslyScanned()
    }
    
    // A full scan stands until the user asks for another one by pulling to refresh.
    var hasStoredFullScan: Bool {
        // Check when, and in which database, the BDK wallet was last scanned.
        guard let scannedAt = CacheStore.value(for: CacheKeys.lastBdkFullScan) else { return false }
        guard let databaseCreated = Self.walletDatabaseCreatedAt else { return false }
        
        // Matched to the database it was made in, so a clock corrected in between doesn't matter.
        if let scannedDatabase = CacheStore.value(for: CacheKeys.lastBdkFullScanDatabase) {
            return scannedDatabase == databaseCreated
        }
        
        // A scan stored without its database: make sure it's not older than this database.
        return databaseCreated <= scannedAt
    }
    
    // The wallet database's creation date, in the whole seconds the scan is stored in.
    private static var walletDatabaseCreatedAt: Int? {
        guard let databaseCreated = Connection.walletDatabaseCreationDate else { return nil }
        return Int(databaseCreated.timeIntervalSince1970)
    }
    
    // Keep track of latest full BDK scan.
    func storeFullScanCompletion(ofDatabaseCreatedAt scannedDatabaseCreatedAt: Int?) {
        // A database replaced during the scan isn't the one that was scanned.
        guard let scannedDatabaseCreatedAt, scannedDatabaseCreatedAt == Self.walletDatabaseCreatedAt else {
            self.clearFullScanCompletion()
            return
        }
        
        // The database first, so a scan time is never read beside another database's date.
        CacheStore.set(scannedDatabaseCreatedAt, for: CacheKeys.lastBdkFullScanDatabase)
        CacheStore.set(Int(Date().timeIntervalSince1970), for: CacheKeys.lastBdkFullScan)
    }
    func clearFullScanCompletion() {
        CacheStore.set(nil, for: CacheKeys.lastBdkFullScan)
        CacheStore.set(nil, for: CacheKeys.lastBdkFullScanDatabase)
    }
    
    func didSyncBdkWallet(mayScanAgainForRebuild: Bool = true, completion originalCompletion: @escaping (Bool) -> Void) {
        
        // Handle sync completion.
        var didComplete = false
        func completion(_ success: Bool) {
            DispatchQueue.main.async {
                guard !didComplete else { return }
                didComplete = true
                originalCompletion(success)
            }
        }
        
        // Wait on the scan, and run it if none is running yet.
        let claimedScan = self.claimBdkScan { scanned, waitedOnThisWalletsScan in
            // The running scan checked for a rebuild before one may have been requested.
            if scanned, waitedOnThisWalletsScan, mayScanAgainForRebuild, self.bdkRebuildIsRequested {
                Log.info("A BDK rebuild was requested during the running scan. Will scan again.")
                self.didSyncBdkWallet(mayScanAgainForRebuild: false, completion: originalCompletion)
                return
            }
            completion(scanned)
        }
        guard let scan = claimedScan else {
            Log.info("A BDK full scan is already running. Waiting on it.")
            return
        }
        Log.info("Will sync BDK wallet.")
        
        // TODO: Consider a higher timeout limit for mainnet wallets.
        DispatchQueue.global(qos: .background).asyncAfter(deadline: .now() + 180) {
            guard self.abandonTimedOutBdkScan(scan) else { return }
            Log.info("BDK full scan timed out after 180s; failing so callers don't hang.")
        }
        
        DispatchQueue.global(qos: .background).async {
            // Rebuild the wallet first when the user asked for it.
            if self.bdkRebuildIsRequested {
                guard self.didRebuildBdkWallet() else {
                    self.endBdkScan(scan, scanned: false)
                    return
                }
            }
            
            // Get Electrum Client.
            if self.electrumClient == nil {
                do {
                    self.electrumClient = try ElectrumClient(url: EnvironmentConfig.electrumURL)
                } catch {
                    self.handleError(error: error, row: 222)
                    self.endBdkScan(scan, scanned: false)
                    return
                }
            }
            
            // Bind references locally.
            guard let bdkWallet = self.bdkWallet,
                  let electrumClient = self.electrumClient,
                  let connection = self.connection else {
                self.endBdkScan(scan, scanned: false)
                return
            }
            let scannedDatabaseCreatedAt = Self.walletDatabaseCreatedAt
            Log.info("Will perform a full scan.")
            
            // Build request.
            let syncRequest:FullScanRequest
            do {
                syncRequest = try bdkWallet.startFullScan().build()
            } catch {
                self.handleError(error: error, row: 212)
                self.endBdkScan(scan, scanned: false)
                return
            }
            
            // Run full scan.
            let update:Update
            do {
                update = try electrumClient.fullScan(
                    request: syncRequest,
                    stopGap: UInt64(25),
                    batchSize: UInt64(25),
                    fetchPrevTxouts: true
                )
            } catch {
                self.handleError(error: error, row: 236)
                self.endBdkScan(scan, scanned: false)
                return
            }
            
            // Ensure bdkWallet still exists, and this scan wasn't given up on.
            guard self.bdkWallet === bdkWallet, self.isCurrentBdkScan(scan) else {
                self.endBdkScan(scan, scanned: false)
                return
            }
            
            // Apply update to BDK wallet.
            do {
                try bdkWallet.applyUpdate(update: update)
            } catch {
                self.handleError(error: error, row: 243)
                self.endBdkScan(scan, scanned: false)
                return
            }
            
            // Persist wallet changes, and only then count the full scan as done.
            do {
                let _ = try bdkWallet.persist(connection: connection)
                self.storeFullScanCompletion(ofDatabaseCreatedAt: scannedDatabaseCreatedAt)
            } catch {
                self.handleError(error: error, row: 250)
                
                // The stored data lacks this scan, so the next launch must scan again.
                self.clearFullScanCompletion()
            }
            
            // Update syncing status.
            Log.info("Did sync BDK wallet.")
            self.endBdkScan(scan, scanned: true)
            self.storeChannelClosureTxIDIfFound()
        }
    }
    
    func lightSyncBdkWallet() -> LightSyncOutcome {
        // Stand down while a full scan is running.
        guard !self.bdkWalletIsScanning else {
            Log.info("Skipping light sync — a BDK full scan is in progress.")
            return .skippedForFullScan
        }
        
        // One light sync at a time.
        guard let lightSyncClaim = self.bdkScan.claimLightSync() else {
            if self.bdkScan.lightSyncIsStuck {
                // Waiting won't help.
                // Before the first scan, let the caller scan in full on a new connection instead.
                guard !self.bdkWalletHasBeenScanned else {
                    Log.info("Light sync is stuck behind hung ones. A pull to refresh will start it over.")
                    return .failed
                }
                Log.info("Light sync is stuck behind hung ones. Will reconnect to Electrum.")
                do {
                    self.electrumClient = try ElectrumClient(url: EnvironmentConfig.electrumURL)
                } catch {
                    self.handleError(error: error, row: 563)
                }
                return .failed
            }
            Log.info("Skipping light sync — another one is in progress.")
            return .skippedForLightSync
        }
        defer { self.bdkScan.endLightSync(lightSyncClaim) }
        
        // A hung light sync may have left the Electrum connection stuck, so open a new one.
        if lightSyncClaim.replacesHungSync {
            Log.info("A light sync has hung. Will reconnect to Electrum.")
            SentryManager.countMetric("sync.bdk.lightsync.hung")
            do {
                self.electrumClient = try ElectrumClient(url: EnvironmentConfig.electrumURL)
            } catch {
                self.handleError(error: error, row: 565)
                return .failed
            }
        }

        guard let bdkWallet = self.bdkWallet,
              let electrumClient = self.electrumClient,
              let connection = self.connection else {
            return .failed
        }
        
        // Create sync request.
        let syncRequest:SyncRequest
        do {
            syncRequest = try bdkWallet.startSyncWithRevealedSpks().build()
        } catch {
            self.handleError(error: error, row: 570)
            return .failed
        }
        
        // Create update.
        let update:Update
        do {
            update = try electrumClient.sync(
                request: syncRequest,
                batchSize: UInt64(25),
                fetchPrevTxouts: true
            )
        } catch {
            self.handleError(error: error, row: 582)
            return .failed
        }
        
        // A full scan may have started while this one fetched.
        guard !self.bdkWalletIsScanning else {
            return .skippedForFullScan
        }
        
        // Ensure bdkWallet hasn't been cleared in the meantime.
        guard self.bdkWallet === bdkWallet else {
            return .failed
        }
        
        // Apply update to wallet.
        do {
            try bdkWallet.applyUpdate(update: update)
        } catch {
            self.handleError(error: error, row: 594)
            return .failed
        }
        
        // Persist update to wallet.
        do {
            _ = try bdkWallet.persist(connection: connection)
        } catch {
            self.handleError(error: error, row: 603)
        }
        
        self.storeChannelClosureTxIDIfFound()
        
        return .synced
    }
    
    func getSize(address:String, amountSats:Int, selectedVbyte:Double?) throws -> UInt64 {
        
        let tx = try self.getTx(address: address, amountSats: amountSats, selectedVbyte: selectedVbyte)
        let size = tx.vsize()
        
        return size
    }
    
    // MARK: - Onchain maximum
    
    // Get a placeholder output script to calculate fees before knowing the recipient.
    static var largestCommonOutputScript: Script {
        Script(rawOutputScript: [0x51, 0x20] + [UInt8](repeating: 0, count: 32))
    }
    
    // Get maximum sendable onchain transaction.
    func previewOnchainDrain(toScript script:Script, satPerVb:UInt64) throws -> OnchainDrainPreview {
        guard let wallet = self.bdkWallet else {
            throw WalletError.walletNotInitiated
        }
        
        // Minimum 1 sat/vB.
        let feeRate = try FeeRate.fromSatPerVb(satVb: max(satPerVb, 1))
        
        let psbt = try TxBuilder()
            .drainWallet()
            .drainTo(script: script)
            .feeRate(feeRate: feeRate)
            .finish(wallet: wallet)
        let _ = try wallet.sign(psbt: psbt, signOptions: nil)
        let tx = try psbt.extractTx()
        
        // drainTo produces exactly one output, so its value is the maximum.
        guard let drainOutput = tx.output().first else {
            throw WalletError.drainProducedNoOutput
        }
        
        return OnchainDrainPreview(sendableSats: drainOutput.value, feeSats: try psbt.fee(), vsize: tx.vsize())
    }
    
    // Calculate the maximum sendable onchain amount, with or without known recipient.
    func maximumSendableOnchainDrain(toAddress address:String?, satPerVb:UInt64) throws -> OnchainDrainPreview {

        let script:Script
        if let address = address,
           let parsed = try? Address(address: address, network: EnvironmentConfig.bitcoinDevKitNetwork) {
            // Recipient is known.
            script = parsed.scriptPubkey()
        } else {
            // Recipient is unknown.
            script = BitcoinManager.largestCommonOutputScript
        }
        
        let preview = try self.previewOnchainDrain(toScript: script, satPerVb: satPerVb)
        
        // Verify that LDKNode agrees with BDK's maximum sendable onchain amount.
        // BDK knows nothing about the reserve LDK Node holds back for anchor
        // channels, so it will happily drain it; LDK's spendable balance is the
        // authority on what may actually leave.
        guard let loadedSpendable = BitcoinManager.shared.bittrWallet.satoshisOnchainSpendable else {
            // Balances haven't been read yet, so there's nothing to clamp
            // against. Note this is NOT the same as a spendable balance of zero,
            // which clamps to zero below.
            return preview
        }

        let spendable = UInt64(max(loadedSpendable, 0))
        guard preview.sendableSats + preview.feeSats > spendable else {
            // BDK is already at or under LDKNode's spendable balance, so it's
            // the more conservative of the two. Stick with it.
            return preview
        }
        let clamped = spendable > preview.feeSats ? spendable - preview.feeSats : 0
        return OnchainDrainPreview(sendableSats: clamped, feeSats: preview.feeSats, vsize: preview.vsize)
    }
    
    func maximumSendableOnchainSats(toAddress address:String?, satPerVb:UInt64) throws -> UInt64 {
        return try self.maximumSendableOnchainDrain(toAddress: address, satPerVb: satPerVb).sendableSats
    }
    
    func getTx(address:String, amountSats:Int, selectedVbyte:Double?) throws -> BitcoinDevKit.Transaction {
        
        let details = try self.getPsbt(address: address, amountSats: amountSats, selectedVbyte: selectedVbyte)
        let tx = try details.extractTx()
        
        return tx
    }
    
    func getPsbt(address:String, amountSats:Int, selectedVbyte:Double?) throws -> BitcoinDevKit.Psbt {
        
        guard self.bdkWallet != nil else {
            throw WalletError.walletNotInitiated
        }
        
        let network = EnvironmentConfig.bitcoinDevKitNetwork
        let address = try Address(address: address, network: network)
        let script = address.scriptPubkey()
        var txBuilder = TxBuilder().addRecipient(script: script, amount: BitcoinDevKit.Amount.fromSat(satoshi: UInt64(amountSats)))
        if let selectedVbyte = selectedVbyte {
            // Minimum 1 sat/Vbyte.
            txBuilder = txBuilder.feeRate(feeRate: try FeeRate.fromSatPerVb(satVb: selectedVbyte.wholeSatPerVb))
        }
        let details = try txBuilder.finish(wallet: self.bdkWallet!)
        let _ = try self.bdkWallet!.sign(psbt: details, signOptions: nil)
        
        return details
    }
    
    // Look for the transaction that closed a channel and remember it.
    func storeChannelClosureTxIDIfFound() {
        
        // Nothing to look for until a channel has closed.
        let openFundingTxIDs = self.listChannels().compactMap { $0.fundingTxo?.txid }
        guard let fundingOutpoint = CacheManager.getChannelFundingOutpoint(),
              !openFundingTxIDs.contains(fundingOutpoint.txID) else { return }
        
        DispatchQueue.global(qos: .background).async {
            
            // Bind the wallet locally: resetNodeState can clear it while this
            // closure is parked on the background queue.
            guard let bdkWallet = self.bdkWallet else { return }
            
            for eachCanonicalTx in bdkWallet.transactions() {
                let spendsFundingOutput = eachCanonicalTx.transaction.input().contains { eachInput in
                    eachInput.previousOutput.txid == fundingOutpoint.txID && eachInput.previousOutput.vout == fundingOutpoint.vout
                }
                if spendsFundingOutput {
                    CacheManager.storeChannelClosureTxIDs(txIDs: [eachCanonicalTx.transaction.computeTxid()])
                    CacheManager.removeChannelFundingOutpoint()
                    return
                }
            }
        }
    }
    
    func getBittrAddress() -> String {
        let bittrAddress = self.bdkWallet!.peekAddress(keychain: .external, index: 0).address.description
        return bittrAddress
    }
    
    func revealAddresses(toIndex:Int) {
        guard let bdkWallet = self.bdkWallet else {
            Log.info("BDK wallet unavailable; not revealing addresses to index \(toIndex).")
            return
        }
        // Make sure peeked addresses are also revealed, so that they're updated in any lightSync.
        let newlyRevealedAddresses = bdkWallet.revealAddressesTo(keychain: .external, index: UInt32(toIndex))
        guard newlyRevealedAddresses.count > 0 else { return }
        guard let connection = self.connection else {
            Log.info("No BDK connection; \(newlyRevealedAddresses.count) revealed addresses were not persisted.")
            return
        }

        do {
            _ = try bdkWallet.persist(connection: connection)
        } catch {
            self.handleError(error: error, row: 468)
        }
    }
    
    func getAddress(atIndex:Int, doReveal:Bool = true) -> String? {
        if doReveal { self.revealAddresses(toIndex: atIndex) }
        guard let bdkWallet = self.bdkWallet else {
            Log.info("BDK wallet unavailable; could not derive address at index \(atIndex).")
            return nil
        }
        let thisAddress = bdkWallet.peekAddress(keychain: .external, index: UInt32(atIndex)).address.description
        return thisAddress
    }
}

extension Error {
    
    var isCorruptDatabase:Bool {
        // SQLite's own wording for a damaged file, or one that isn't a database at all.
        let message:String
        switch self as Error {
        case SqliteError.Sqlite(let rusqliteError): message = rusqliteError
        case LoadWithPersistError.Persist(let errorMessage): message = errorMessage
        default: return false
        }
        return message.contains("database disk image is malformed") || message.contains("file is not a database")
    }
}

extension String {
    
    func isValidMnemonic() -> Bool {
        do {
            _ = try BitcoinDevKit.Mnemonic.fromString(mnemonic: self)
            return true
        } catch {
            // Could not generate mnemonic.
            return false
        }
    }
}
