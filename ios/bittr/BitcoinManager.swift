//
//  BitcoinManager.swift
//  bittr
//
//  Created by Tom Melters on 18/07/2023.
//

import Foundation
import LDKNode
import BitcoinDevKit
import CryptoKit

class BitcoinManager {
    
    // LDK Node
    public var ldkNode: LDKNode.Node?
    private var network: LDKNode.Network
    private(set) var lastWalletSyncFailed = false
    
    // LDK Node single-flight startup guard.
    private let nodeStartLock = NSLock()
    private var isStartingNode = false
    private var isRemovingWallet = false
    private var nodeStartCompletions = [(Bool) -> Void]()
    
    // BDK
    @Locked var bdkWallet: BitcoinDevKit.Wallet? = nil
    @Locked var electrumClient: BitcoinDevKit.ElectrumClient? = nil
    @Locked var connection: BitcoinDevKit.Connection? = nil
    let bdkStartLock = NSLock()
    let bdkScan = BdkScanState()
    
    // General
    private let storageManager = LightningStorage()
    var xpub = ""
    var coreVC:CoreViewController?

    // Prevent reconstructing foreign LDK Node data
    var didQuarantineForeignState = false
    
    // Bittr wallet
    var bittrWallet = BittrWallet()
    
    // Onchain address management
    var isManagingOnchainAddresses = false
    
    // Event listener
    private var eventListener: Task<Void, Never>?
    
    // Shared
    class var shared: BitcoinManager {
        struct Singleton {
            static let instance = BitcoinManager(network: EnvironmentConfig.ldkNetwork)
        }
        return Singleton.instance
    }
    
    init(network: LDKNode.Network) {
        self.network = network
    }
    
    deinit {
        self.cancelEventListener()
    }
    
    // MARK: Manage LDKNode starting.
    enum NodeStartDecision {
        case proceed         // LDKNode hasn't been started yet.
        case startInFlight   // LDKNode is already being started.
        case alreadyRunning  // LDKNode is already running.
        case walletRemoval   // The wallet is being removed.
    }
    
    /// Claims the right to start the node.
    ///
    /// - Parameter onInFlightStart: called on the main thread with the outcome of
    ///   the start that is *already* running, but only when `.startInFlight` is
    ///   returned. Callers that can't just walk away from a start they didn't win
    ///   (they've raised a spinner, or they're a retry after a hang) must pass this
    ///   — otherwise their branch is a silent dead end for as long as that start runs.
    func claimNodeStart(onInFlightStart: ((Bool) -> Void)? = nil) -> NodeStartDecision {
        nodeStartLock.lock()
        defer { nodeStartLock.unlock() }

        if isRemovingWallet {
            return .walletRemoval
        }
        if isStartingNode {
            if let onInFlightStart {
                nodeStartCompletions.append(onInFlightStart)
            }
            return .startInFlight
        }
        if ldkNode != nil, status()?.isRunning == true {
            return .alreadyRunning
        }
        isStartingNode = true
        return .proceed
    }

    /// Runs the node start that `claimNodeStart()` just granted, releasing the
    /// single-flight flag however `start` exits. Owning both sides of the guard here
    /// is what makes it unleakable: a caller can't return early past the release, and
    /// nothing outside this method is in a position to bypass it.
    func runClaimedNodeStart(_ start: () -> Bool) -> Bool {
        var didStart = false
        defer { endNodeStart(didStart: didStart) }
        didStart = start()
        return didStart
    }

    /// Keeps any node from starting until `endWalletRemoval()`. Refused while a start is in flight.
    func claimWalletRemoval() -> Bool {
        nodeStartLock.lock()
        defer { nodeStartLock.unlock() }
        guard !isStartingNode else { return false }
        isRemovingWallet = true
        return true
    }
    
    func endWalletRemoval() {
        nodeStartLock.lock()
        isRemovingWallet = false
        nodeStartLock.unlock()
    }

    private func endNodeStart(didStart: Bool) {
        nodeStartLock.lock()
        isStartingNode = false
        let completions = nodeStartCompletions
        nodeStartCompletions.removeAll()
        nodeStartLock.unlock()

        guard !completions.isEmpty else { return }
        DispatchQueue.main.async {
            completions.forEach { $0(didStart) }
        }
    }
    
    func didStartLDK() -> Bool {
        
        // Rotate the previous LDK Node log.
        try? FileManager.rotateLDKNodeLog()
        
        // Keep the channel state out of iCloud/Finder backups.
        LightningStorage.excludeFromBackup()
        
        // Set mnemonic string.
        guard let mnemonicString = CacheManager.getMnemonic() else {
            Log.info("Could not get mnemonic from cache.")
            SentryManager.capture("Could not get mnemonic from cache.", context: "BitcoinManager row 71")
            return false
        }
        
        // Build new node.
        let newLdkNode: Node
        do {
            newLdkNode = try self.nodeBuilder(mnemonic: mnemonicString).build()
        } catch {
            Log.info("Could not build newLdkNode. \(error)")
            SentryManager.capture(error, context: "BitcoinManager row 130")
            return false
        }
        
        // Start new node.
        guard self.didStartNode(newLdkNode) else {
            return false
        }
        
        // Successful start.
        self.ldkNode = newLdkNode
        return true
    }
    
    private func nodeBuilder(mnemonic:String) -> Builder {
        
        // Congifure LDK Node settings.
        let correctListeningAddresses = EnvironmentConfig.isDevelopment ? ["0.0.0.0:19735"] : ["0.0.0.0:9735"]
        
        let config = Config(
            storageDirPath: self.storageManager.getDocumentsDirectory(),
            network: self.network,
            listeningAddresses: correctListeningAddresses,
            announcementAddresses: nil,
            nodeAlias: nil,
            trustedPeers0conf: [EnvironmentConfig.lightningNodeId],
            probingLiquidityLimitMultiplier: UInt64(3),
            anchorChannelsConfig: AnchorChannelsConfig(
                trustedPeersNoReserve: [ PublicKey(EnvironmentConfig.lightningNodeId) ],
                perChannelReserveSats: UInt64(1000)),
            routeParameters: nil
        )
        
        // Set LDK background syncing.
        let backgroundSync = BackgroundSyncConfig(
            onchainWalletSyncIntervalSecs: 30,
            lightningWalletSyncIntervalSecs: 30,
            feeRateCacheUpdateIntervalSecs: 300
        )
        // Set Esplora sync config (to be used in non-mainnet environments)
        let esploraSyncConfig = EsploraSyncConfig(backgroundSyncConfig: .some(backgroundSync))
        // Set Electrum sync config (to be used in mainnnet)
        let electrumSyncConfig = ElectrumSyncConfig(backgroundSyncConfig: .some(backgroundSync))

        // Node builder.
        let builder = Builder.fromConfig(config: config)
        builder.setEntropyBip39Mnemonic(mnemonic: mnemonic, passphrase: "")
        
        // Configure LSP2 liquidity source to allow channels to be used up to 100% capacity.
        builder.setLiquiditySourceLsps2(
            nodeId: PublicKey(EnvironmentConfig.lightningNodeId),
            address: EnvironmentConfig.lightningNodeAddress,
            token: ""
        )
        
        // Set correct network.
        switch network {
        case .bitcoin:
            builder.setGossipSourceRgs(rgsServerUrl: EnvironmentConfig.RGSServerURLs.bitcoin)
            builder.setChainSourceElectrum(serverUrl: EnvironmentConfig.electrumURL, config: electrumSyncConfig)
        case .regtest:
            builder.setChainSourceEsplora(serverUrl: EnvironmentConfig.EsploraURLs.regtest, config: esploraSyncConfig)
        case .signet:
            builder.setChainSourceEsplora(serverUrl: EnvironmentConfig.EsploraURLs.signet, config: esploraSyncConfig)
        case .testnet:
            builder.setGossipSourceRgs(rgsServerUrl: EnvironmentConfig.RGSServerURLs.testnet)
            builder.setChainSourceEsplora(serverUrl: EnvironmentConfig.EsploraURLs.testnet, config: esploraSyncConfig)
        }
        return builder
    }
    
    enum LightningStateOwner {
        case thisWallet
        case anotherWallet
        case unknown
    }
    
    func lightningStateOwner(of mnemonic:String) -> LightningStateOwner {
        // Check whether a mnemonic matches LDK Node's lightning data for this wallet.
        
        // LDK Node can't take an invalid phrase.
        guard mnemonic.isValidMnemonic() else { return .anotherWallet }
        guard self.claimNodeStart() == .proceed else { return .unknown }
        var owner = LightningStateOwner.unknown
        _ = self.runClaimedNodeStart {
            do {
                _ = try self.nodeBuilder(mnemonic: mnemonic).build()
                owner = .thisWallet
            } catch LDKNode.BuildError.WalletSetupFailed {
                Log.info("The Lightning data doesn't belong to this recovery phrase.")
                owner = .anotherWallet
            } catch {
                Log.info("The Lightning data couldn't be checked against this recovery phrase. \(error)")
                SentryManager.capture(error, context: "lightningStateOwner")
            }
            return false
        }
        return owner
    }
    
    // Start an already-built node, retrying for chain source-related failures.
    private func didStartNode(_ node: Node) -> Bool {
        
        // Date and time of 1st attempt.
        let startedAt = Date()
        var attempt = 1
        
        // Start 2nd and 3rd attempts after 1 and 3 seconds, respectively.
        let nodeStartRetryDelays: [TimeInterval] = [1, 3]
        
        while true {
            do {
                try node.start()
                Log.info("Did start newLdkNode on attempt \(attempt).")
                return true
            } catch {
                Log.info("Could not start newLdkNode (attempt \(attempt)). \(error)")
                
                // Check whether we've already done 3 attempts.
                let hasAttemptsLeft = attempt <= nodeStartRetryDelays.count
                // Only retry if less than 10 seconds have passed in total.
                let isWithinDeadline = -startedAt.timeIntervalSinceNow < 10
                
                guard hasAttemptsLeft, isWithinDeadline, Self.isRetryableNodeStartError(error) else {
                    SentryManager.capture(error, context: "BitcoinManager row 147")
                    return false
                }
                
                // Wait 1 or 3 seconds before retrying.
                Thread.sleep(forTimeInterval: nodeStartRetryDelays[attempt - 1])
                attempt += 1
            }
        }
    }
    
    private static func isRetryableNodeStartError(_ error: Error) -> Bool {
        // Only retry for errors that are connectivity-related.
        guard let nodeError = error as? NodeError else { return false }
        switch nodeError {
        case .FeerateEstimationUpdateFailed,
             .FeerateEstimationUpdateTimeout,
             .ConnectionFailed:
            return true
        default:
            return false
        }
    }
    
    func getNewMnemonic() throws -> String {
        // New mnemonic.
        Log.info("Creating a new mnemonic.")
        try CacheManager.ensureNoWalletExists()
        return LDKNode.generateEntropyMnemonic(wordCount: .words12).description
    }
    
    func didGetLatestBlockHeight() async -> Bool {
        
        var receivedDictionary:NSDictionary
        do {
            receivedDictionary = try await withCheckedThrowingContinuation { continuation in
                Task {
                    let blockHeightURL = "\(EnvironmentConfig.explorerURL)/api/blocks/tip/height"
                    await CallsManager.makeApiCall(url: blockHeightURL, parameters: nil, getOrPost: .get) { result in
                        switch result {
                        case .success(let receivedDictionary):
                            continuation.resume(returning: receivedDictionary)
                        case .failure(let error):
                            continuation.resume(throwing: error)
                        }
                    }
                }
            }
        } catch {
            SentryManager.capture(error, context: "BitcoinManager row 385")
            Log.info("Could not download latest block height.")
            return false
        }
        
        if let blockHeight = receivedDictionary["result"] as? Int {
            Log.info("Block height: \(blockHeight)")
            self.bittrWallet.currentHeight = blockHeight
            CacheManager.cachedHeight = blockHeight
            return true
        } else {
            SentryManager.capture("Could not get latest block height. \(receivedDictionary)", context: "BitcoinManager row 377")
            Log.info("Could not download latest block height.")
            return false
        }
    }
    
    func handleError(error:Error, row:Int) {
        Log.info("Some error occurred. \(error.localizedDescription)")
        SentryManager.capture(error, context: "BitcoinManager row \(row)")
        SentryManager.countMetric("sync.walletsync.failure")
    }
    
    
    func connectToLightningPeer() async -> Bool {
        
        let didEstablishPeerConnection = await self.didEstablishPeerConnection()
        
        if !didEstablishPeerConnection {
            do {
                let nodeId = EnvironmentConfig.lightningNodeId
                try self.ldkNode?.disconnect(nodeId: nodeId)
            } catch {
                let errorMessage:String = {
                    if let nodeError = error as? NodeError {
                        return handleNodeError(nodeError).title + ", " + handleNodeError(nodeError).detail
                    } else {
                        return "No error message"
                    }
                }()
                Log.info("Can't disconnect from peer: \(errorMessage).")
                SentryManager.capture(error, context: "BitcoinManager row 277")
            }
        }
        
        return didEstablishPeerConnection
    }
    
    
    func didEstablishPeerConnection() async -> Bool {
        
        return await withTaskGroup(of: Bool.self) { group -> Bool in
            
            // Peer connection task.
            group.addTask {
                do {
                    try await self.connect(
                        nodeId: EnvironmentConfig.lightningNodeId,
                        address: EnvironmentConfig.lightningNodeAddress,
                        persist: true
                    )
                    Log.info("Did connect to peer.")
                    return true
                } catch {
                    let errorMessage:String = {
                        if let nodeError = error as? NodeError {
                            return handleNodeError(nodeError).title + ", " + handleNodeError(nodeError).detail
                        } else {
                            return "No error message"
                        }
                    }()
                    // Handle UI error showing here, like showing an alert
                    Log.info("Can't connect to peer: \(errorMessage).")
                    SentryManager.capture(error, context: "BitcoinManager row 319")
                    return false
                }
            }
            
            // 5 second timer.
            group.addTask {
                do {
                    try await Task.sleep(nanoseconds: UInt64(5) * NSEC_PER_SEC)
                } catch {
                    return false
                }
                Log.info("Connecting to peer takes too long.")
                return false
            }
            
            // Result of whichever task succeeds first.
            let first = await group.next() ?? false
            group.cancelAll()
            return first
        }
    }
    
    func stop() throws {
        self.cancelEventListener()
        if let actualLdkNode = ldkNode {
            try actualLdkNode.stop()
        }
    }
    
    func nodeId() -> String? {
        return self.ldkNode?.nodeId()
    }
    
    func signMessage(message: String) async throws -> String {
        guard let data = message.data(using: .utf8) else {
            throw NSError(domain: "InvalidInput", code: 0, userInfo: [NSLocalizedDescriptionKey: "Invalid input string. Couldn't convert to UTF8 data."])
        }
        
        guard let actualLdkNode = self.ldkNode else {
            throw NSError(domain: "NodeUnavailable", code: 0, userInfo: [NSLocalizedDescriptionKey: "Lightning node is not available."])
        }

        let bytes = [UInt8](data)
        let signedMessage = actualLdkNode.signMessage(msg: bytes)

        return signedMessage
    }
    
    func listPeers() -> [PeerDetails] {
        return self.ldkNode?.listPeers() ?? []
    }
    
    func listPayments() -> [PaymentDetails] {
        guard let node = self.ldkNode else { return [] }
        return node.listPayments()
    }

    func listChannels() -> [LDKNode.ChannelDetails] {
        guard let node = self.ldkNode else { return [] }
        return node.listChannels()
    }

    /// Whether it is safe to wipe the wallet from the device.
    ///
    /// Returns true only when there are no open channels AND no closed-channel
    /// funds are still settling on-chain. Wiping before this is true deletes
    /// the LDK channel state (channel monitors) needed to sweep those funds —
    /// and a BIP39 seed alone CANNOT reconstruct it. For a force-closed channel
    /// the to_local output is locked behind a CSV delay (~1 day) and only swept
    /// once it expires, so wiping early means permanent loss.
    ///
    /// If the node isn't running we can't verify the state, so we return false
    /// (refuse the wipe) rather than risk it.
    func channelsFullyClosedAndSwept() -> Bool {
        guard let node = self.ldkNode else { return false }
        let balances = node.listBalances()
        return self.listChannels().isEmpty
            && balances.totalLightningBalanceSats == 0
            && balances.pendingBalancesFromChannelClosures.isEmpty
    }
    
    func connect(nodeId: PublicKey, address: String, persist: Bool) async throws {
        guard let node = self.ldkNode else { throw WalletError.walletNotInitiated }
        try node.connect(
            nodeId: nodeId,
            address: address,
            persist: persist
        )
    }
    
    func status() -> NodeStatus? {
        let status = self.ldkNode?.status()
        return status
    }
    
    func lightSync(completion: @escaping (Bool) -> Void) {
        
        guard (self.bdkWallet != nil &&
               self.electrumClient != nil &&
               self.coreVC != nil &&
               self.getEsploraClient() != nil &&
               self.ldkNode != nil ) else {
            completion(false)
            return
        }
        
        DispatchQueue.global(qos: .background).async {
            Log.info("Will light sync wallet.")
            guard let node = self.ldkNode else {
                DispatchQueue.main.async { completion(false) }
                return
            }
            
            // Light sync BDK.
            _ = self.lightSyncBdkWallet()
            
            // Check pending balances.
            let balances = node.listBalances()
            let pendingClosureSatoshis = balances.pendingClosureSatoshis(openChannelIds: self.listChannels().map { $0.channelId })
            
            // Check if any changes have been found.
            if self.bittrWallet.satoshisOnchain != Int(balances.totalOnchainBalanceSats) || self.bittrWallet.pendingBalancesFromChannelClosures != pendingClosureSatoshis || self.bittrWallet.allTransactions.count != self.listPayments().count {
                Log.info("Did find updates in light sync.")
                
                DispatchQueue.main.async {
                    // Update HomeVC, MoveVC and SendVC data.
                    self.coreVC!.homeVC!.loadWalletData()
                    self.coreVC!.homeVC!.moveVC?.updateLabels()
                    self.coreVC!.homeVC!.sendVC?.setSendAllLabel()
                    completion(true)
                }
                
                Task {
                    // Get latest block height.
                    guard await self.didGetLatestBlockHeight() else { return }
                    
                    // Reset HomeVC table with latest block height.
                    DispatchQueue.main.async {
                        self.coreVC?.homeVC?.homeTableView?.reloadData()
                    }
                }
            } else {
                DispatchQueue.main.async { completion(false) }
            }
        }
    }
    
    func getFeeEstimates() async -> FeeEstimates? {

        let feeDictionary: NSDictionary
        do {
            feeDictionary = try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<NSDictionary, Error>) in
                Task {
                    await CallsManager.makeApiCall(url: "https://mempool.space/api/v1/fees/precise", parameters: nil, getOrPost: .get, timeout: 10) { result in
                        switch result {
                        case .success(let receivedDictionary):
                            // Build a fresh dictionary of validated Double fee rates: skip any
                            // non-numeric entries instead of force-casting them, and never mutate
                            // the dictionary being enumerated.
                            let normalized = NSMutableDictionary()
                            for (key, value) in receivedDictionary {
                                guard let feeKey = key as? String, let feeRate = value as? Double else { continue }
                                // Minimum fee is 1 sat/vByte; LDKNode requires a rounded number.
                                normalized[feeKey] = feeRate < 1 ? Double(1) : feeRate.rounded()
                            }
                            continuation.resume(returning: normalized)
                        case .failure(let error):
                            continuation.resume(throwing: error)
                        }
                    }
                }
            }
        } catch {
            SentryManager.capture(error, context: "BitcoinManager row 385")
            return nil
        }

        // A response missing any of the three rates is unusable — treat it as a
        // failed fetch rather than handing back a half-filled struct that every
        // call site would have to re-check.
        guard let fastest = feeDictionary["fastestFee"] as? Double,
              let hour = feeDictionary["hourFee"] as? Double,
              let economy = feeDictionary["economyFee"] as? Double else {
            Log.info("Fee estimate response was missing one or more expected rates.")
            return nil
        }
        
        // Remember the rate that worked.
        CacheManager.storeLastKnownFeeRate(fastest)
        
        return FeeEstimates(fastest: fastest, hour: hour, economy: economy)
    }
    
    func syncWallets() throws {
        guard let node = self.ldkNode else { throw WalletError.walletNotInitiated }
        do {
            try node.syncWallets()
            self.lastWalletSyncFailed = false
        } catch {
            self.lastWalletSyncFailed = true
            throw error
        }
    }
    
    func getInvoice(amountMsat: UInt64, description:String, expirySecs:UInt32) async -> Bolt11Invoice? {
        do {
            let invoice = try await self.receivePayment(
                amountMsat: amountMsat,
                description: description,
                expirySecs: expirySecs)
            Log.info("Did create invoice.")
            return invoice
        } catch {
            Log.info("Couldn't create invoice.")
            SentryManager.capture(error, context: "BitcoinManager row 470")
            return nil
        }
    }
    
    func receivePayment(amountMsat: UInt64, description: String, expirySecs: UInt32) async throws -> Bolt11Invoice {
        guard let node = self.ldkNode else { throw WalletError.walletNotInitiated }
        let invoiceDescription = Bolt11InvoiceDescription.direct(description: description)
        let invoice = try node.bolt11Payment().receive(amountMsat: amountMsat, description: invoiceDescription, expirySecs: expirySecs)
        return invoice
    }
    
    func receivePaymentWithHash(amountMsat: UInt64, descriptionHash: String, expirySecs: UInt32) async throws -> Bolt11Invoice {
        guard let node = self.ldkNode else { throw WalletError.walletNotInitiated }
        let invoiceDescription = Bolt11InvoiceDescription.hash(hash: descriptionHash)
        let invoice = try node.bolt11Payment().receive(amountMsat: amountMsat, description: invoiceDescription, expirySecs: expirySecs)
        return invoice
    }
    
    func sendPayment(invoice: Bolt11Invoice) throws -> PaymentHash {
        guard let node = self.ldkNode else { throw WalletError.walletNotInitiated }
        return try node.bolt11Payment().send(invoice: invoice, routeParameters: nil)
    }

    func sendZeroAmountPayment(invoice: Bolt11Invoice, amount:Int) throws -> PaymentHash {
        guard let node = self.ldkNode else { throw WalletError.walletNotInitiated }
        return try node.bolt11Payment().sendUsingAmount(invoice: invoice, amountMsat: UInt64(amount*1000), routeParameters: nil)
    }
    
    func sendBolt12Payment(offer:LDKNode.Offer, amount:Int) throws -> PaymentId? {
        let maxFeeMsat = ((amount*1000)/100) + 50_000 // 1% of amount, plus 50 satoshis.
        let routeConfig = RouteParametersConfig(
            maxTotalRoutingFeeMsat: UInt64(maxFeeMsat),
            maxTotalCltvExpiryDelta: 1008,
            maxPathCount: 10,
            maxChannelSaturationPowerOfHalf: 2)
        guard let node = self.ldkNode else { throw WalletError.walletNotInitiated }
        let paymentId = try node.bolt12Payment().sendUsingAmount(offer: offer, amountMsat: UInt64(amount*1000), quantity: nil, payerNote: nil, routeParameters: routeConfig)
        return paymentId
    }
    
    func getNewOnchainAddress() -> String? {
        guard let node = self.ldkNode else { return nil }
        do {
            let newAddress = try node.onchainPayment().newAddress()
            return newAddress.description
        } catch {
            return nil
        }
    }
    
    // The user intends to send an onchain transaction, not emptying their funds.
    func sendOnchainPayment(address:String, amountSats:UInt64, feeRateSatVb:UInt64) throws -> String {
        guard let node = self.ldkNode else { throw WalletError.walletNotInitiated }
        
        // Set fee rate (minimum 1sat/Vbyte).
        let feeRate = LDKNode.FeeRate.fromSatPerVbUnchecked(satVb: max(feeRateSatVb, 1))
        
        // Broadcast transaction.
        let onchainID = try node.onchainPayment().sendToAddress(address: address, amountSats: amountSats, feeRate: feeRate)
        
        // Return transaction ID.
        return onchainID.description
    }
    
    // The user intends to empty their onchain funds.
    func sendAllOnchainPayment(address:String, feeRateSatVb:UInt64) throws -> String {
        guard let node = self.ldkNode else { throw WalletError.walletNotInitiated }
        
        // Set fee rate (minimum 1sat/Vbyte).
        let feeRate = LDKNode.FeeRate.fromSatPerVbUnchecked(satVb: max(feeRateSatVb, 1))
        
        // Broadcast transaction.
        let onchainID = try node.onchainPayment().sendAllToAddress(address: address, retainReserve: true, feeRate: feeRate)
        
        // Return transaction ID.
        return onchainID.description
    }
    
    func getPaymentDetails(paymentHash: PaymentHash) -> PaymentDetails? {
        guard let node = self.ldkNode else { return nil }
        return node.payment(paymentId: paymentHash)
    }
    
    func getEsploraClient() -> EsploraClient? {
        return EsploraClient(url: EnvironmentConfig.esploraURL)
    }
    
    func deleteDocuments() throws {
        try FileManager.default.deleteAllContentsInDocumentsDirectory(keeping: LightningStorage.quarantineDirectoryName)
    }
    
    func resetNodeState() {
        Log.info("🔍 [DEBUG] BitcoinManager - Resetting node state")
        
        // Clear node reference
        self.ldkNode = nil
        self.cancelEventListener()
        
        // Under the start lock, so a BDK start in progress finishes first and nothing reads these halfway.
        self.bdkStartLock.lock()
        
        // Clear wallet reference
        self.bdkWallet = nil
        
        // Clear connection reference
        self.connection = nil
        
        // Clear electrum client reference
        self.electrumClient = nil
        
        // Clear what the scan flags say about the wallet we just discarded.
        self.clearBdkScanState()
        
        // Reset other state variables
        self.xpub = ""
        self.bdkStartLock.unlock()
        
        Log.info("🔍 [DEBUG] BitcoinManager - Node state reset completed")
    }
    
    func listenForEvents() {
    
        self.eventListener?.cancel()
        self.eventListener = Task { [weak self] in
            guard let self else { return }
            
            while !Task.isCancelled {
                // Bind the node once per iteration: resetNodeState (wallet
                // wipe) can nil ldkNode at any moment — including while this
                // loop is suspended inside nextEventAsync — so a re-read
                // force-unwrap here can crash mid-reset. The bound reference
                // keeps this iteration safe; the next iteration exits.
                guard let node = self.ldkNode else { return }
                let event = await node.nextEventAsync()
                if Task.isCancelled { break }
                await MainActor.run {
                    self.coreVC?.ldkEventReceived(event: event)
                }

                try? node.eventHandled()
            }
        }
    }
    
    func cancelEventListener() {
        self.eventListener?.cancel()
        self.eventListener = nil
    }
    
    func closeChannel(userChannelId: ChannelId, counterPartyNodeId:PublicKey) throws {
        try self.ldkNode!.closeChannel(
            userChannelId: userChannelId,
            counterpartyNodeId: counterPartyNodeId
        )
    }

    func connectOpenChannel(
        nodeId: PublicKey,
        address: String,
        channelAmountSats: UInt64,
        pushToCounterpartyMsat: UInt64?,
        channelConfig: ChannelConfig?,
        announceChannel: Bool = false
    ) async throws -> UserChannelId {
        let userChannelId = try self.ldkNode!.openChannel(
            nodeId: nodeId,
            address: address,
            channelAmountSats: channelAmountSats,
            pushToCounterpartyMsat: pushToCounterpartyMsat,
            channelConfig: nil
        )
        return userChannelId
    }

    func forceCloseChannel(userChannelId: ChannelId, counterPartyNodeId:PublicKey) throws {
        // TODO: This currently doesn't work properly because the bittr node is in the trusted_peers_no_reserve
        try self.ldkNode!.forceCloseChannel(userChannelId: userChannelId,
                                            counterpartyNodeId: counterPartyNodeId, reason: "" )
    }
    
    func getPrivatePublicKeyForPath(path: String) throws -> (privateKeyHex: String, publicKeyHex: String) {
        // Determine network based on environment
        let network: KeyDerivationNetwork = EnvironmentConfig.isDevelopment ? .testnet : .mainnet
        
        // Create SimpleKeyDerivation instance with the stored mnemonic
        guard let mnemonic = CacheManager.getMnemonic() else {
            throw WalletError.walletNotInitiated
        }
        let keyDerivation = try SimpleKeyDerivation(mnemonic: mnemonic, network: network)
            
        // Derive keys for the given path
        let (privateKeyHex, publicKeyHex) = try keyDerivation.getPrivatePublicKeyForPath(path)

        return (privateKeyHex, publicKeyHex)
    }

        
    func signMessageForPath(path: String, message: String) throws -> String {
        // Get private keys in hex format (to be used in the message signing function)
        let (privateKey, _) = try getPrivatePublicKeyForPath(path: path)

        return try BitcoinMessage.sign(message: message, privateKeyHex: privateKey, segwitType: .p2wpkh)
    }
    
    func defaultBip84SigningPath(addressIndex: Int = 0, account: Int = 0, change: Int = 0) -> String {
        let coinType = EnvironmentConfig.isDevelopment ? 1 : 0
        return "m/84'/\(coinType)'/\(account)'/\(change)/\(addressIndex)"
    }
    
}

extension String {
    
    func bolt11Invoice() -> LDKNode.Bolt11Invoice? {
        do {
            let invoice = try LDKNode.Bolt11Invoice.fromStr(invoiceStr: self)
            return invoice
        } catch {
            return nil
        }
    }
}

/// Recommended on-chain fee rates in sat/vByte, already normalized by
/// `getFeeEstimates()`: each rate is at least 1 and rounded, as LDKNode requires.
struct FeeEstimates {
    let fastest: Double
    let hour: Double
    let economy: Double
}

enum WalletError: Error {
    case walletNotInitiated
    case clientNotInitiated
    /// A drain PSBT finished but carried no output, so there is no maximum to read.
    case drainProducedNoOutput
    /// The stored wallet database was written on a different network to this build's.
    case storedWalletOnAnotherNetwork
}

// A value read and replaced from several threads.
@propertyWrapper
final class Locked<Value> {
    
    private let lock = NSLock()
    private var value: Value
    
    init(wrappedValue: Value) {
        self.value = wrappedValue
    }
    
    var wrappedValue: Value {
        get { self.lock.withLock { self.value } }
        set {
            // Hand the old value out, so it's freed outside the lock.
            _ = self.lock.withLock { () -> Value in
                let replaced = self.value
                self.value = newValue
                return replaced
            }
        }
    }
}

extension FileManager {
    
    func deleteAllContentsInDocumentsDirectory(keeping keptName:String) throws {
        let contents = try contentsOfDirectory(at: LightningStorage.documentsURL, includingPropertiesForKeys: nil, options: [])
        for fileURL in contents where fileURL.lastPathComponent != keptName {
            try removeItem(at: fileURL)
        }
    }
}

extension Connection {
    
    static var walletDataDirectoryURL: URL {
        return URL.documentsDirectory.appendingPathComponent("wallet_data")
    }
    
    // When the stored database was created.
    static var walletDatabaseCreationDate: Date? {
        let path = Connection.walletDataDirectoryURL.appendingPathComponent("wallet.sqlite").path
        let attributes = try? FileManager.default.attributesOfItem(atPath: path)
        return attributes?[.creationDate] as? Date
    }
    
    // Open the stored wallet database.
    static func open() throws -> Connection {
        let documentsDirectoryURL = URL.documentsDirectory
        let walletDataDirectoryURL = Connection.walletDataDirectoryURL
        
        try FileManager.default.ensureDirectoryExists(at: walletDataDirectoryURL)
        try FileManager.default.removeOldFlatFileIfNeeded(at: documentsDirectoryURL)
        let persistenceBackendPath = walletDataDirectoryURL.appendingPathComponent("wallet.sqlite")
            .path
        let connection = try Connection(path: persistenceBackendPath)
        return connection
    }
    
    // Throw the stored wallet away and open an empty database in its place.
    static func recreate() throws -> Connection {
        let walletDataDirectoryURL = Connection.walletDataDirectoryURL
        
        if FileManager.default.fileExists(atPath: walletDataDirectoryURL.path) {
            try FileManager.default.removeItem(at: walletDataDirectoryURL)
        }
        
        return try Connection.open()
    }
}

extension FileManager {

    func ensureDirectoryExists(at url: URL) throws {
        var isDir: ObjCBool = false
        if fileExists(atPath: url.path, isDirectory: &isDir) {
            if !isDir.boolValue {
                try removeItem(at: url)
            }
        }
        if !fileExists(atPath: url.path) {
            try createDirectory(at: url, withIntermediateDirectories: true, attributes: nil)
        }
    }

    func removeOldFlatFileIfNeeded(at directoryURL: URL) throws {
        let flatFileURL = directoryURL.appendingPathComponent("wallet_data")
        var isDir: ObjCBool = false
        if fileExists(atPath: flatFileURL.path, isDirectory: &isDir) {
            if !isDir.boolValue {
                try removeItem(at: flatFileURL)
            }
        }
    }
}

extension String {    
    func sha256() -> String {
        let data = self.data(using: .utf8)!
        let hash = SHA256.hash(data: data)
        return hash.map { String(format: "%02x", $0) }.joined()
    }
}
