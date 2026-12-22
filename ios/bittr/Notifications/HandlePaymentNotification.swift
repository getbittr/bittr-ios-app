//
//  HandlePaymentNotification.swift
//  bittr
//
//  Created by Tom Melters on 08/02/2024.
//

import UIKit
import LDKNode

extension CoreViewController {
    
    func handlePayoutNotification(_ notification:BittrNotification) {
        Log.info("Will handle payout notification.")
        
        guard !self.payoutIsAlreadyRunning() else { return }
        
        guard !self.walletIsBeingRemoved else {
            Log.info("Wallet is being removed; ignoring payout.")
            return
        }
        
        if let notificationId = notification.notificationID, self.payoutIsAnswered(notificationId) {
            Log.info("Bittr has already answered this payout; ignoring replay.")
            // A held payout may still show the syncing card.
            if self.lightningNotification?.notificationID == notificationId {
                self.hideLoading()
            }
            self.stopWaitingForPayout(notificationId)
            return
        }
        
        self.lightningNotification = notification
        
        if !self.userHasSignedIn {
            Log.info("User hasn't signed in yet. Storing notification for later.")
            // No alert: let them unlock as quickly as possible.
        } else if BitcoinManager.shared.status()?.isRunning != true {
            Log.info("Node hasn't started yet.")
            self.showLoading(id: TestID.Loading.syncingWallet, message: Language.getWord(withID: "syncingwallet3"))
        } else {
            Log.info("Node is running. Will process notification.")
            if !notification.wasNotified {
                // App was open when notification came in.
                Log.info("Will notify user of alert.")
                self.showAlert(id: TestID.Alert.payout, title: Language.getWord(withID: "bittrpayout"), message: Language.getWord(withID: "newbittrpayment"), buttons: [.action(Language.getWord(withID: "okay")) { self.triggerPayout(notification.notificationID) }])
            } else {
                // App was closed when notification came in and was subsequently opened.
                Log.info("User has been notified of alert.")
                self.triggerPayout(notification.notificationID)
            }
        }
    }
    
    // Receiving needs the running node, not the sync. A swap update still waits for the sync.
    @discardableResult
    func handleHeldReceives() -> Bool {
        guard self.userHasSignedIn, !self.isConnectingToPeer, !self.walletIsBeingRemoved, !CacheManager.walletRemovalIsInProgress(), BitcoinManager.shared.status()?.isRunning == true else { return false }
        var didHandle = false
        if self.incomingPaymentIsWaiting {
            self.handleHTLCNotification()
            if self.isHandlingIncomingHTLC { return true }
            didHandle = true
        }
        if let heldPush = self.lightningNotification, heldPush.type != .swap, self.deferredPayoutChoice == nil, self.showsNoAlertOrLoading() || self.syncingCardIsUp() {
            self.handlePush(heldPush)
            didHandle = true
        }
        return didHandle
    }
    
    func handleHTLCNotification() {
        Log.info("Will handle HTLC (incoming payment) notification. signedIn=\(self.userHasSignedIn) synced=\(self.walletHasSynced) alreadyHandling=\(self.isHandlingIncomingHTLC)")
        if !self.userHasSignedIn {
            self.incomingPaymentIsWaiting = true
            // No alert: let them unlock as quickly as possible.
        } else if BitcoinManager.shared.status()?.isRunning != true {
            self.incomingPaymentIsWaiting = true
            self.showLoading(id: TestID.Loading.syncingWallet, message: Language.getWord(withID: "syncingwallet3"))
        } else {
            // The incoming payment can be triggered from both the HTLC-resume push
            // AND a Live Activity tap around the same time — handle it only once.
            guard !self.isHandlingIncomingHTLC else {
                Log.info("Incoming HTLC already being handled; ignoring duplicate trigger.")
                self.incomingPaymentIsWaiting = false
                return
            }
            guard UIApplication.shared.applicationState == .active else {
                // Tell bittr once the app is back in front.
                Log.info("App not active; incoming HTLC waits until it is.")
                self.incomingPaymentIsWaiting = true
                return
            }
            self.isHandlingIncomingHTLC = true
            UserDefaults.standard.removeObject(forKey: "pendingSwapResume")
            self.triggerHTLCReady()
        }
    }
    
    func triggerHTLCReady() {
        self.incomingPaymentIsWaiting = false
        CacheManager.didHandleIncomingPaymentPushes(arrivedBefore: Date())
        self.showLoading(id: TestID.Loading.receivingPayment, message: Language.getWord(withID: "receivingpayment"))
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.5) {
            self.facilitateHTLCReady()
        }
    }
    
    func handleHTLCExpiredNotification(_ notification: BittrNotification) {
        // Payment already failed; don't show any "incoming payment" modal. A later one may still be waiting.
        CacheManager.didHandleIncomingPaymentPushes(arrivedBefore: notification.date ?? Date())
        self.incomingPaymentIsWaiting = false
        let title = notification.headerText ?? Language.getWord(withID: "htlc_expired_title")
        let body = notification.bodyText?.escapedForAttributed() ?? Language.getWord(withID: "htlc_expired_body")
        self.launchQuestion(question: title, answer: body, type: nil)
    }
    
    private func facilitateHTLCReady() {
        guard let depositCode = BitcoinManager.shared.bittrWallet.ibanEntities.first(where: { !$0.yourUniqueCode.isEmpty })?.yourUniqueCode else {
            self.hideLoading()
            self.isHandlingIncomingHTLC = false
            self.showAlert(id: TestID.Alert.incomingPayment, title: Language.getWord(withID: "incomingpayment"), message: Language.getWord(withID: "bittrpayoutfail"), buttons: [.dismiss(Language.getWord(withID: "close"))])
            return
        }
        guard let pubkey = BitcoinManager.shared.nodeId() else {
            self.hideLoading()
            self.isHandlingIncomingHTLC = false
            self.showAlert(id: TestID.Alert.incomingPayment, title: Language.getWord(withID: "incomingpayment"), message: Language.getWord(withID: "bittrpayoutfail2"), buttons: [.dismiss(Language.getWord(withID: "close"))])
            return
        }
        Task {
            // bittr can only release the payment over a live peer connection.
            if !isConnectedToPeer() {
                let didConnect = await BitcoinManager.shared.didEstablishPeerConnection()
                guard didConnect else {
                    await MainActor.run {
                        self.hideLoading()
                        self.isHandlingIncomingHTLC = false
                        
                        // Still waiting, so the next unlock tries again if the lock takes this alert away.
                        self.incomingPaymentIsWaiting = true
                        self.showAlert(title: Language.getWord(withID: "incomingpayment"), message: Language.getWord(withID: "couldntconnect"), buttons: [.dismiss(Language.getWord(withID: "close")) { self.incomingPaymentIsWaiting = false }, .action(Language.getWord(withID: "tryagain")) { self.handleHTLCNotification() }])
                    }
                    return
                }
            }
            let timestamp = Int(Date().timeIntervalSince1970)
            let message = "htlc_ready:\(depositCode):\(timestamp)"
            do {
                let signature = try await BitcoinManager.shared.signMessage(message: message)
                let response = try await BittrService.shared.htlcReady(depositCode: depositCode, timestamp: timestamp, pubkey: pubkey, signature: signature)
                await MainActor.run {
                    self.hideLoading()
                    self.isHandlingIncomingHTLC = false
                    if response.success, response.action == "resumed" {
                        // No alert – the incoming payment screen will show automatically
                    } else if response.success, response.action == "failed_timeout" {
                        self.showAlert(id: TestID.Alert.incomingPayment, title: Language.getWord(withID: "incomingpayment"), message: Language.getWord(withID: "bittrpayoutfail"), buttons: [.dismiss(Language.getWord(withID: "close"))])
                    } else {
                        // Backend returned 200 with success == false: translate
                        // the raw error code into a friendly message.
                        Log.info("htlc_ready failed: \(response.error ?? "unknown")")
                        self.showAlert(id: TestID.Alert.incomingPayment, title: Language.getWord(withID: "incomingpayment"), message: self.htlcReadyFriendlyMessage(forCode: response.error), buttons: [.dismiss(Language.getWord(withID: "close"))])
                    }
                }
            } catch {
                await MainActor.run {
                    self.hideLoading()
                    self.isHandlingIncomingHTLC = false
                    // A non-2xx response makes htlcReady throw
                    // BittrServiceError.serverError(<raw code>), so pull the code
                    // out and map it too — otherwise the raw code (e.g.
                    // "no_held_htlc") would reach the user via localizedDescription.
                    Log.info("htlc_ready error: \(error.localizedDescription)")
                    var code: String? = nil
                    if let bittrError = error as? BittrServiceError, case let .serverError(message) = bittrError {
                        code = message
                    }
                    self.showAlert(id: TestID.Alert.incomingPayment, title: Language.getWord(withID: "incomingpayment"), message: self.htlcReadyFriendlyMessage(forCode: code), buttons: [.dismiss(Language.getWord(withID: "close"))])
                }
            }
        }
    }

    // Maps a raw /htlc-interceptor/ready error code to a user-friendly message so
    // the backend's codes never reach the alert. "no_held_htlc" = Bittr is no
    // longer holding the inbound HTLC (the payment expired before the app came
    // online); anything else falls back to the generic processing-failed message.
    func htlcReadyFriendlyMessage(forCode code: String?) -> String {
        if code == "no_held_htlc" {
            return Language.getWord(withID: "htlcnoheld")
        }
        return Language.getWord(withID: "bittrpayoutfail2")
    }

    func payoutIsAlreadyRunning() -> Bool {
        if self.isHandlingPayout {
            Log.info("Payout already being handled; ignoring duplicate trigger.")
        }
        return self.isHandlingPayout
    }
    
    func rememberAnsweredPayout(_ notificationId: String) {
        CacheManager.rememberAnsweredPayout(notificationId)
        self.stopWaitingForPayout(notificationId)
    }
    
    // Answered by bittr, or paid through one of its invoices.
    func payoutIsAnswered(_ notificationId: String) -> Bool {
        return CacheManager.payoutWasAnswered(notificationId) || CacheManager.payoutInvoiceHashes(notificationId).contains { BitcoinManager.shared.getPaymentDetails(paymentHash: $0)?.status == .succeeded }
    }
    
    func stopWaitingForPayout(_ notificationId: String) {
        if self.lightningNotification?.notificationID == notificationId {
            self.lightningNotification = nil
        }
        CacheManager.didHandlePayoutPushes(notificationId)
    }
    
    // Close gives the payout up; bittr offers it again through the pending-payout check.
    func showPayoutRetryAlert(_ message: String, notificationId: String, retry: @escaping () -> Void) {
        self.showAlert(title: Language.getWord(withID: "bittrpayout"), message: message, buttons: [.dismiss(Language.getWord(withID: "close")) { self.stopWaitingForPayout(notificationId) }, .action(Language.getWord(withID: "tryagain"), retry)])
    }
    
    func payoutIsStillWaiting(_ notificationId: String?) -> Bool {
        guard let current = self.lightningNotification, current.notificationID == notificationId, !self.payoutIsAnswered(notificationId ?? "") else {
            Log.info("This payout is no longer waiting; ignoring old button.")
            return false
        }
        return true
    }
    
    func triggerPayout(_ notificationId: String?) {
        guard !self.payoutIsAlreadyRunning(), self.payoutIsStillWaiting(notificationId) else { return }
        // Anything after this first attempt asks the user again.
        self.lightningNotification?.wasNotified = false
        self.isHandlingPayout = true
        self.showLoading(id: TestID.Loading.receivingPayment, message: Language.getWord(withID: "receivingpayment"))
        DispatchQueue.main.asyncAfter(deadline: .now() + 1) {
            guard self.payoutIsStillWaiting(notificationId) else {
                self.hideLoading()
                self.isHandlingPayout = false
                return
            }
            self.facilitateNotificationPayout()
        }
    }
    
    func facilitateNotificationPayout() {
        Log.info("Will start payout process.")
        
        guard !self.walletIsBeingRemoved else {
            Log.info("Wallet is being removed; not starting payout.")
            self.hideLoading()
            self.isHandlingPayout = false
            return
        }
        
        self.isHandlingPayout = true
        
        // Extract required data.
        guard
            self.lightningNotification != nil,
            let notificationId = self.lightningNotification!.notificationID,
            let amountMsat = self.lightningNotification!.amountMsat
        else {
            Log.info("No notification available for handling.")
            SentryManager.capture("Required data unavailable while trying to handle notification payout.", context: "HandlePaymentNotification row 108")
            self.hideLoading()
            self.isHandlingPayout = false
            self.lightningNotification = nil
            self.showAlert(title: Language.getWord(withID: "bittrpayout"), message: Language.getWord(withID: "bittrpayoutfail"), buttons: [.dismiss(Language.getWord(withID: "close"))])
            return
        }
        
        guard !self.payoutIsAnswered(notificationId) else {
            Log.info("Bittr has already answered this payout; not requesting it again.")
            self.hideLoading()
            self.isHandlingPayout = false
            self.rememberAnsweredPayout(notificationId)
            return
        }
            
        // Get pubkey.
        guard let pubkey:String = BitcoinManager.shared.nodeId() else {
            Log.info("Pubkey unavailable.")
            self.hideLoading()
            self.isHandlingPayout = false
            self.showPayoutRetryAlert(Language.getWord(withID: "bittrpayoutfail2"), notificationId: notificationId) { self.retryPayout(notificationId) }
            return
        }

        // Call payoutLightning in an async context
        if isConnectedToPeer() {
            Log.info("Is connected to peer.")
            
            Task {
                // Create invoice.
                guard let invoice = await BitcoinManager.shared.getInvoice(
                    amountMsat: UInt64(amountMsat),
                    description: notificationId,
                    expirySecs: 3600)
                else {
                    DispatchQueue.main.async {
                        self.hideLoading()
                        self.isHandlingPayout = false
                        self.lightningNotification = nil
                        self.showAlert(title: Language.getWord(withID: "bittrpayout"), message: Language.getWord(withID: "bittrpayoutfail"), buttons: [.dismiss(Language.getWord(withID: "close"))])
                    }
                    return
                }
                
                // Its payment is recognised by this hash alone.
                if let invoiceHash = invoice.description.getInvoiceHash() {
                    CacheManager.rememberPayoutInvoice(paymentHash: invoiceHash, notificationId: notificationId)
                    if let paymentDetails = BitcoinManager.shared.getPaymentDetails(paymentHash: invoiceHash) {
                        CacheManager.storeInvoiceTimestamp(preimage: paymentDetails.cacheID, timestamp: Int(Date().timeIntervalSince1970))
                        CacheManager.storeInvoiceDescription(preimage: paymentDetails.cacheID, desc: notificationId)
                        Log.info("Did cache invoice data.")
                    }
                }
                
                // Sign message.
                let lightningSignature:String
                do {
                    lightningSignature = try await BitcoinManager.shared.signMessage(message: notificationId)
                    Log.info("Did sign message.")
                } catch {
                    // Couldn't sign notification ID.
                    DispatchQueue.main.async {
                        SentryManager.capture(error, context: "HandlePaymentNotification row 163")
                        self.hideLoading()
                        self.isHandlingPayout = false
                        self.lightningNotification = nil
                        self.showAlert(title: Language.getWord(withID: "bittrpayout"), message: Language.getWord(withID: "bittrpayoutfail"), buttons: [.dismiss(Language.getWord(withID: "close"))])
                    }
                    return
                }
                
                // Send response to Bittr.
                do {
                    let payoutResponse = try await BittrService.shared.payoutLightning(notificationId: notificationId, invoice: invoice.description, signature: lightningSignature, pubkey: pubkey)
                    
                    Log.info("Payout successful.")
                    Log.debug("PreImage: \(payoutResponse.preImage ?? "N/A")")
                    DispatchQueue.main.async {
                        self.rememberAnsweredPayout(notificationId)
                        self.hideLoading()
                        self.isHandlingPayout = false
                    }
                } catch {
                    Log.info("Error occurred: \(error.localizedDescription)")
                    DispatchQueue.main.async {
                        self.hideLoading()
                        self.isHandlingPayout = false
                        var sendToSentry = true
                        
                        if let bittrServiceError = error as? BittrServiceError {
                            switch bittrServiceError {
                            case .channelFullWithSwapSuggestion(let message, let suggestedAmount):
                                // Handle channel full with swap suggestion
                                sendToSentry = false
                                self.handleChannelFullWithSwapSuggestion(message: message, suggestedAmount: suggestedAmount, notificationId: notificationId)
                            case .paymentProcessing(let message):
                                // Already on its way, so there's nothing to retry. Not a fault, so
                                // kept out of Sentry. If the attempt fails, bittr can ask again.
                                sendToSentry = false
                                self.stopWaitingForPayout(notificationId)
                                self.showAlert(title: Language.getWord(withID: "bittrpayout"), message: message, buttons: [.dismiss(Language.getWord(withID: "close"))])
                            case .unclearPayoutResponse:
                                // Silent if the payout has arrived meanwhile.
                                if self.lightningNotification?.notificationID == notificationId {
                                    self.showPayoutRetryAlert(Language.getWord(withID: "bittrpayoutretry"), notificationId: notificationId) { self.retryPayout(notificationId) }
                                }
                            case .paymentTooLarge(let message):
                                // Permanent: resending the same amount will fail again, so no
                                // retry. Expected business rule, not a fault — keep it out of Sentry.
                                sendToSentry = false
                                self.showAlert(title: Language.getWord(withID: "bittrpayout"), message: message, buttons: [.dismiss(Language.getWord(withID: "close"))])
                                self.lightningNotification = nil
                            case .serverError(let message):
                                if message.contains("try again"), self.lightningNotification != nil {
                                    self.showPayoutRetryAlert(message, notificationId: notificationId) { self.retryPayout(notificationId) }
                                } else {
                                    self.showAlert(title: Language.getWord(withID: "bittrpayout"), message: message, buttons: [.dismiss(Language.getWord(withID: "close"))])
                                    if message == "This payment has already been processed." {
                                        // No need to notify Sentry.
                                        sendToSentry = false
                                        self.rememberAnsweredPayout(notificationId)
                                    }
                                    self.lightningNotification = nil
                                }
                            default:
                                self.showAlert(title: Language.getWord(withID: "bittrpayout"), message: error.localizedDescription, buttons: [.dismiss(Language.getWord(withID: "close"))])
                                self.lightningNotification = nil
                            }
                        } else if error is URLError || error is DecodingError {
                            if self.lightningNotification?.notificationID == notificationId {
                                self.showPayoutRetryAlert(Language.getWord(withID: "bittrpayoutretry"), notificationId: notificationId) { self.retryPayout(notificationId) }
                            }
                        } else {
                            if error.localizedDescription.contains("try again"), self.lightningNotification != nil {
                                self.showPayoutRetryAlert("\(error.localizedDescription)", notificationId: notificationId) { self.retryPayout(notificationId) }
                            } else {
                                self.showAlert(title: Language.getWord(withID: "bittrpayout"), message: "\(error.localizedDescription)", buttons: [.dismiss(Language.getWord(withID: "close"))])
                                self.lightningNotification = nil
                            }
                        }
                        
                        if sendToSentry, EnvironmentConfig.isProduction {
                            SentryManager.capture(error, context: "HandlePaymentNotification row 152")
                        }
                    }
                }
            }
        } else {
            Log.info("Not connected to peer.")
            DispatchQueue.main.async {
                self.hideLoading()
                self.isHandlingPayout = false
                self.showPayoutRetryAlert(Language.getWord(withID: "couldntconnect"), notificationId: notificationId) { self.reconnectToPeer(notificationId) }
            }
        }
    }
    
    
    func retryPayout(_ notificationId: String) {
        guard !self.payoutIsAlreadyRunning(), self.payoutIsStillWaiting(notificationId) else { return }
        self.showLoading(message: Language.getWord(withID: "receivingpayment"))
        self.facilitateNotificationPayout()
    }
    
    func reconnectToPeer(_ notificationId: String) {
        guard !self.payoutIsAlreadyRunning(), self.payoutIsStillWaiting(notificationId) else { return }
        self.isHandlingPayout = true
        self.showLoading(message: Language.getWord(withID: "receivingpayment"))
        Task {
            _ = await BitcoinManager.shared.didEstablishPeerConnection()
            DispatchQueue.main.async {
                self.facilitateNotificationPayout()
            }
        }
    }
    
    func ldkEventReceived(event:LDKNode.Event) {
        
        Log.debug("Event found. \(event)")
        
        if CacheManager.hasHandledEvent(event: "\(event)"), !event.isPaymentFailed() {
            // Event has already been handled.
            Log.info("Event was handled before.")
        } else {
            // New event.
            CacheManager.didHandleEvent(event: "\(event)")
            
            switch event {
            case .paymentReceived(paymentId: _, paymentHash: let paymentHash, amountMsat: _, customRecords: _):
                
                if let paymentDetails = BitcoinManager.shared.getPaymentDetails(paymentHash: paymentHash) {
                    Log.info("Did receive payment details.")
                    
                    if let payoutId = CacheManager.payoutForInvoice(paymentHash: paymentHash) {
                        // This is an incoming Bittr payout.
                        self.checkPaymentWithBittr(paymentPreimage: paymentDetails.kind.transactionID ?? paymentDetails.id, paymentDetails: paymentDetails, isFundingTransaction: false, payoutId: payoutId)
                    } else {
                        // This is a normal incoming payment.
                        let thisTransaction = paymentDetails.createTransaction(bittrTransactions: nil)
                        self.launchTransactionVC(thisTransaction: thisTransaction, paymentDetails: paymentDetails)
                    }
                }
            case .channelClosed(channelId: _, userChannelId: _, counterpartyNodeId: _, reason: let reason):
                DispatchQueue.main.async {
                    var answer = Language.getWord(withID: "closedlightningchannel2")
                    if reason != nil {
                        switch reason! {
                        case .counterpartyForceClosed(peerMsg: _):
                            answer = answer.replacingOccurrences(of: "<reason>", with: Language.getWord(withID: "closedlightningchannel3") + Language.getWord(withID: "counterpartyForceClosed"))
                        case .holderForceClosed(broadcastedLatestTxn: _):
                            answer = answer.replacingOccurrences(of: "<reason>", with: Language.getWord(withID: "closedlightningchannel3") + Language.getWord(withID: "holderForceClosed"))
                        case .legacyCooperativeClosure:
                            answer = answer.replacingOccurrences(of: "<reason>", with: Language.getWord(withID: "closedlightningchannel3") + Language.getWord(withID: "legacyCooperativeClosure"))
                        case .counterpartyInitiatedCooperativeClosure:
                            answer = answer.replacingOccurrences(of: "<reason>", with: Language.getWord(withID: "closedlightningchannel3") + Language.getWord(withID: "counterpartyInitiatedCooperativeClosure"))
                        case .locallyInitiatedCooperativeClosure:
                            answer = answer.replacingOccurrences(of: "<reason>", with: Language.getWord(withID: "closedlightningchannel3") + Language.getWord(withID: "locallyInitiatedCooperativeClosure"))
                        case .commitmentTxConfirmed:
                            answer = answer.replacingOccurrences(of: "<reason>", with: Language.getWord(withID: "closedlightningchannel3") + Language.getWord(withID: "commitmentTxConfirmed"))
                        case .fundingTimedOut:
                            answer = answer.replacingOccurrences(of: "<reason>", with: Language.getWord(withID: "closedlightningchannel3") + Language.getWord(withID: "fundingTimedOut"))
                        case .processingError(err: let err):
                            answer = answer.replacingOccurrences(of: "<reason>", with: Language.getWord(withID: "closedlightningchannel3") + err.lowercased().escapedForAttributed())
                        case .disconnectedPeer:
                            answer = answer.replacingOccurrences(of: "<reason>", with: Language.getWord(withID: "closedlightningchannel3") + Language.getWord(withID: "disconnectedPeer"))
                        case .outdatedChannelManager:
                            answer = answer.replacingOccurrences(of: "<reason>", with: Language.getWord(withID: "closedlightningchannel3") + Language.getWord(withID: "outdatedChannelManager"))
                        case .counterpartyCoopClosedUnfundedChannel:
                            answer = answer.replacingOccurrences(of: "<reason>", with: Language.getWord(withID: "closedlightningchannel3") + Language.getWord(withID: "counterpartyCoopClosedUnfundedChannel"))
                        case .fundingBatchClosure:
                            answer = answer.replacingOccurrences(of: "<reason>", with: Language.getWord(withID: "closedlightningchannel3") + Language.getWord(withID: "fundingBatchClosure"))
                        case .htlCsTimedOut:
                            answer = answer.replacingOccurrences(of: "<reason>", with: Language.getWord(withID: "closedlightningchannel3") + Language.getWord(withID: "htlCsTimedOut"))
                        case .peerFeerateTooLow(peerFeerateSatPerKw: _, requiredFeerateSatPerKw: _):
                            answer = answer.replacingOccurrences(of: "<reason>", with: Language.getWord(withID: "closedlightningchannel3") + Language.getWord(withID: "peerFeerateTooLow"))
                        case .locallyCoopClosedUnfundedChannel:
                            answer = answer.replacingOccurrences(of: "<reason>", with: Language.getWord(withID: "closedlightningchannel3") + Language.getWord(withID: "locallyCoopClosedUnfundedChannel"))
                        }
                    }
                    answer = answer.replacingOccurrences(of: "<reason>", with: "")
                    if !self.removingWalletForIncorrectPin {
                        self.launchQuestion(question: Language.getWord(withID: "closedlightningchannel"), answer: answer, type: nil)
                    }
                    self.syncLDKnode()
                }
            case .channelPending(channelId: _, userChannelId: _, formerTemporaryChannelId: _, counterpartyNodeId: _, fundingTxo: let fundingTxo):
                
                // New Bittr channel. Only a payout whose request has gone out can have opened it.
                let payoutId = self.lightningNotification?.notificationID.flatMap { CacheManager.payoutInvoiceHashes($0).isEmpty ? nil : $0 }
                self.checkPaymentWithBittr(paymentPreimage: fundingTxo.txid, paymentDetails: nil, isFundingTransaction: true, payoutId: payoutId)
                
            case .paymentSuccessful(paymentId: _, paymentHash: let paymentHash, paymentPreimage: _, feePaidMsat: let feePaidMsat):
                
                let paymentDetails = BitcoinManager.shared.getPaymentDetails(paymentHash: paymentHash)
                
                SentryManager.countMetric(paymentDetails?.kind.isBolt12 == true ? "lightning.bolt12payment.success" : "lightning.payment.success")
                
                if let paymentDetails {
                    
                    // Create transaction item.
                    let newTransaction = paymentDetails.createTransaction(bittrTransactions: nil)
                    if feePaidMsat != nil, Int(feePaidMsat!/1000) > 0 {
                        CacheManager.storePaymentFees(preimage: newTransaction.id, fees: Int(feePaidMsat!/1000))
                        newTransaction.fee = Int(feePaidMsat!/1000)
                    }
                    
                    // Check if SendVC or ReceiveVC is open.
                    DispatchQueue.main.async {
                        let sendVC = (self.homeVC!.presentedViewController as? SendViewController ?? self.homeVC!.moveVC?.presentedViewController as? SendViewController)
                        let receiveVC = (self.homeVC!.presentedViewController as? ReceiveViewController ?? self.homeVC!.moveVC?.presentedViewController as? ReceiveViewController)
                        if sendVC ?? receiveVC != nil {
                            // SendVC or ReceiveVC if open. Handle transaction there.
                            (sendVC ?? receiveVC)!.addNewPaymentToTable(thisPayment: paymentDetails)
                        } else {
                            // Handle transaction in HomeVC.
                            if let homeVC = self.homeVC {
                                homeVC.addLightningTransaction(thisTransaction: newTransaction, paymentDetails: paymentDetails)
                                if !newTransaction.isSwap, !newTransaction.isSwapPayment {
                                    let presentTransactionVC = { [weak homeVC] in
                                        guard let homeVC else { return }
                                        homeVC.tappedTransaction = newTransaction
                                        homeVC.performSegue(withIdentifier: "HomeToTransaction", sender: homeVC)
                                    }
                                    if self.transactionScreenMustWait() {
                                        self.transactionScreensWaiting.append(presentTransactionVC)
                                    } else {
                                        presentTransactionVC()
                                    }
                                }
                            }
                            CacheManager.storeLightningTransaction(newTransaction)
                        }
                    }
                }
            case .paymentFailed(paymentId: _, paymentHash: _, reason: let reason):
                
                // Check if SendVC or ReceiveVC is active.
                DispatchQueue.main.async {
                    let sendVC = (self.homeVC!.presentedViewController as? SendViewController ?? self.homeVC!.moveVC?.presentedViewController as? SendViewController)
                    let receiveVC = (self.homeVC!.presentedViewController as? ReceiveViewController ?? self.homeVC!.moveVC?.presentedViewController as? ReceiveViewController)
                    let swapVC = self.swapVC
                    
                    // Update views.
                    sendVC?.nextLabel.alpha = 1
                    sendVC?.nextSpinner.stopAnimating()
                    sendVC?.confirmSendVC?.confirmLabel.alpha = 1
                    sendVC?.confirmSendVC?.confirmSpinner.stopAnimating()
                    sendVC?.resetFields()
                    
                    // Parse failure reason.
                    let reasonID:String
                    switch reason {
                    case .none: reasonID = "noReason"
                    case .some(let receivedReason):
                        switch receivedReason {
                        case .recipientRejected: reasonID = "recipientRejected"
                        case .userAbandoned: reasonID = "userAbandoned"
                        case .retriesExhausted: reasonID = "retriesExhausted"
                        case .paymentExpired: reasonID = "paymentExpired"
                        case .routeNotFound: reasonID = "routeNotFound"
                        case .unexpectedError: reasonID = "unexpectederror"
                        case .unknownRequiredFeatures: reasonID = "unknownRequiredFeatures"
                        case .invoiceRequestExpired: reasonID = "invoiceRequestExpired"
                        case .invoiceRequestRejected: reasonID = "invoiceRequestRejected"
                        case .blindedPathCreationFailed: reasonID = "blindedPathCreationFailed"
                        }
                    }
                    let failureReason = Language.getWord(withID: reasonID)
                    
                    // Report to Sentry.
                    SentryManager.countMetric("lightning.payment.failure.\(reasonID)")
                    
                    // Show alert.
                    let reasonText = failureReason.isEmpty ? "" : " \(failureReason)."
                    self.showAlert(presentingController: sendVC ?? receiveVC ?? swapVC, title: Language.getWord(withID: "paymentfailed"), message: Language.getWord(withID: "paymentfailed2").replacingOccurrences(of: "<reason>", with: reasonText), buttons: [.dismiss(Language.getWord(withID: "okay"))])
                }
                
            case .paymentClaimable(paymentId: _, paymentHash: _, claimableAmountMsat: _, claimDeadline: _, customRecords: _):
                return
            case .paymentForwarded(prevChannelId: _, nextChannelId: _, prevUserChannelId: _, nextUserChannelId: _, prevNodeId: _, nextNodeId: _, totalFeeEarnedMsat: _, skimmedFeeMsat: _, claimFromOnchainTx: _, outboundAmountForwardedMsat: _):
                return
            case .channelReady(channelId: _, userChannelId: _, counterpartyNodeId: _, fundingTxo: _):
                self.syncLDKnode()
            case .splicePending(channelId: let channelId, userChannelId: let userChannelId, counterpartyNodeId: let counterpartyNodeId, newFundingTxo: let newFundingTxo):
                return
            case .spliceFailed(channelId: let channelId, userChannelId: let userChannelId, counterpartyNodeId: let counterpartyNodeId, abandonedFundingTxo: let abandonedFundingTxo):
                return
            }
        }
    }
    
    func launchTransactionVC(thisTransaction:Transaction, paymentDetails:PaymentDetails?) {
        
        DispatchQueue.main.async {
            // Add and cache transaction.
            self.homeVC?.addLightningTransaction(thisTransaction: thisTransaction, paymentDetails: paymentDetails)
            CacheManager.storeLightningTransaction(thisTransaction)
            
            // Launch TransactionVC after ReceiveVC has dismissed.
            let presentTransactionVC = { [weak self] in
                guard let self else { return }
                if thisTransaction.isBittr {
                    self.receivedBittrTransaction = thisTransaction
                } else {
                    self.homeVC?.tappedTransaction = thisTransaction
                }
                if thisTransaction.isSwapPayment {
                    SwapManager.openCompletedSwapTransaction(dateID: thisTransaction.lnDescription, homeVC: self.homeVC)
                } else {
                    self.homeVC?.performSegue(withIdentifier: "HomeToTransaction", sender: self)
                }
            }
            if self.transactionScreenMustWait() {
                self.transactionScreensWaiting.append(presentTransactionVC)
            } else if let receiveVC = self.receiveVC {
                receiveVC.dismiss(animated: true, completion: presentTransactionVC)
            } else {
                presentTransactionVC()
            }
        }
    }
    
    func transactionScreenMustWait() -> Bool {
        return !self.userHasSignedIn || self.currentPage != .home || self.homeVC?.presentedViewController is TransactionViewController
    }
    
    func presentWaitingTransactionScreen() {
        DispatchQueue.main.async {
            guard self.userHasSignedIn, self.currentPage == .home, self.homeVC?.presentedViewController == nil, !self.transactionScreensWaiting.isEmpty else { return }
            self.transactionScreensWaiting.removeFirst()()
        }
    }
    
    func checkPaymentWithBittr(paymentPreimage:String, paymentDetails:PaymentDetails?, isFundingTransaction:Bool, payoutId:String?) {
        
        // Don't doublecheck transaction against API.
        if CacheManager.getSentToBittr().contains(paymentPreimage) {
            Log.info("Transaction has already been checked with Bittr.")
            for eachTransaction in self.homeVC!.visibleTransactions {
                if eachTransaction.id == paymentPreimage {
                    Log.info("Found correct transaction in transactions table.")
                    DispatchQueue.main.async {
                        let presentTransactionVC = { [weak self] in
                            guard let self else { return }
                            self.receivedBittrTransaction = eachTransaction
                            self.homeVC?.performSegue(withIdentifier: "HomeToTransaction", sender: self)
                        }
                        if self.transactionScreenMustWait() {
                            self.transactionScreensWaiting.append(presentTransactionVC)
                        } else {
                            presentTransactionVC()
                        }
                    }
                }
            }
            return
        }
        
        // Get deposit codes.
        var depositCodes = [String]()
        for eachIbanEntity in BitcoinManager.shared.bittrWallet.ibanEntities {
            if eachIbanEntity.yourUniqueCode != "" {
                depositCodes += [eachIbanEntity.yourUniqueCode]
            }
        }
        
        DispatchQueue.global(qos: .background).asyncAfter(deadline: .now() + 3) {
            Log.info("Did wait to start API call.")
            
            Task {
                do {
                    let bittrApiTransactions = try await BittrService.shared.fetchBittrTransactions(txIds: [paymentPreimage], depositCodes: depositCodes)
                    Log.info("Bittr transactions: \(bittrApiTransactions.count)")
                    
                    // Debug: Print the raw API response data
                    if bittrApiTransactions.count > 0, let firstTransaction = bittrApiTransactions.first {
                        Log.info("DEBUG - Bittr API returned transaction:")
                    }
                    
                    CacheManager.updateSentToBittr(txids: [paymentPreimage])
                    
                    if bittrApiTransactions.count == 1, bittrApiTransactions.first != nil, bittrApiTransactions.first!.txId == paymentPreimage {
                        DispatchQueue.main.async {
                            
                            // Add payout ID to cache.
                            if let notificationId = payoutId {
                                CacheManager.storeInvoiceDescription(preimage: paymentPreimage, desc: notificationId)
                                // A new channel doesn't prove which payout it's for; that payout's payment does.
                                if !isFundingTransaction {
                                    self.rememberAnsweredPayout(notificationId)
                                }
                            }
                            
                            // Create transaction object.
                            let thisTransaction = bittrApiTransactions.first!.createTransaction(isFundingTransaction: isFundingTransaction)
                            self.launchTransactionVC(thisTransaction: thisTransaction, paymentDetails: nil)
                        }
                    } else {
                        Log.info("channelPending: Received no transaction details from Bittr API.")
                        Log.debug("Funding txid: \(paymentPreimage)")
                        if paymentDetails != nil {
                            let thisTransaction = paymentDetails!.createTransaction(bittrTransactions: nil)
                            self.launchTransactionVC(thisTransaction: thisTransaction, paymentDetails: paymentDetails!)
                        }
                    }
                } catch {
                    Log.info("channelPending Bittr error: \(error.localizedDescription)")
                    DispatchQueue.main.async {
                        SentryManager.capture(error, context: "HandlePaymentNotification row 453")
                        if paymentDetails != nil {
                            let thisTransaction = paymentDetails!.createTransaction(bittrTransactions: nil)
                            self.launchTransactionVC(thisTransaction: thisTransaction, paymentDetails: paymentDetails!)
                        }
                    }
                }
            }
        }
    }
    
    func syncLDKnode() {
        if BitcoinManager.shared.status()?.isRunning == true, !self.isContinuingStartWallet {
            DispatchQueue.global(qos: .userInitiated).async {
                do {
                    // Sync LDK node.
                    try BitcoinManager.shared.syncWallets()
                } catch {
                    Log.info("Could not sync LDK node. \(error.localizedDescription)")
                    SentryManager.capture(error, context: "HandlePaymentNotification row 484")
                    return
                }
                Log.info("Did sync LDK node.")
                
                // Fetch channel details.
                let channels = BitcoinManager.shared.listChannels()
                Log.info("Did list channels.")
                
                // Reset balance and transactions.
                DispatchQueue.main.async {
                    BitcoinManager.shared.bittrWallet.lightningChannels = channels
                    Log.info("Will reload wallet data.")
                    self.homeVC!.loadWalletData()
                }
            }
        }
    }
    
    func handleSwapNotificationFromBackground(_ notification: BittrNotification) {
        
        guard notification.swapID != nil else {
            Log.info("Swap ID is nil.")
            self.forgetHeldSwapPush()
            return
        }
            
        Log.info("Received swap notification from background for ID.")
        
        // Leave an open swap screen as it is; while locked, the push waits for the PIN.
        if self.userHasSignedIn, self.swapScreenIsVisible() {
            Log.info("A swap screen is already on screen. Only alert about the update.")
            self.forgetHeldSwapPush()
            self.alertAboutSwapUpdate(notification)
            return
        }
        
        // Check if user is signed in (PIN has been entered)
        if !self.userHasSignedIn {
            Log.info("User hasn't signed in yet, store notification for later.")
            self.lightningNotification = notification
            
            self.showAlert(title: Language.getWord(withID: "swapstatusupdate"), message: Language.getWord(withID: "pleasesignin"), buttons: [.dismiss(Language.getWord(withID: "okay"))])
        } else if !self.walletHasSynced {
            Log.info("Wallet hasn't synced yet.")
            self.lightningNotification = notification
            self.showLoading(id: TestID.Loading.syncingWallet, message: Language.getWord(withID: "syncingwallet3"))
        } else {
            // User is signed in, handle notification immediately
            self.handleSwapNotificationImmediately()
        }
    }
    
    func handleSwapNotificationImmediately() {
        self.forgetHeldSwapPush()
        self.hideLoading()
        
        guard CacheManager.getLatestSwap() != nil else { return }
        Log.info("Loaded swap details from background.")
        
        guard UIApplication.shared.applicationState == .active else {
            Log.info("App not active; skipping swap-status presentation.")
            return
        }
        
        self.presentSwapStatus()
    }
    
    // A payout's push stays held; only a swap's is let go here.
    func forgetHeldSwapPush() {
        if self.lightningNotification?.type == .swap {
            self.lightningNotification = nil
        }
    }
    
    func swapScreenIsVisible() -> Bool {
        if let swapVC = self.swapVC, swapVC.presentingViewController != nil || swapVC.parent != nil {
            return true
        }
        if let statusVC = self.homeVC?.swapStatusVC, statusVC.presentingViewController != nil || statusVC.parent != nil {
            return true
        }
        return false
    }
    
    func alertAboutSwapUpdate(_ notification: BittrNotification) {
        guard let pushedID = notification.swapID,
              let status = notification.status,
              let pushedSwap = SwapManager.loadSwapDetails(forPushedID: pushedID)?.toSwap(),
              !self.swapIsOnScreen(boltzID: pushedSwap.boltzID) else { return }
        
        let needsClaim = pushedSwap.swapDirection == .lightningToOnchain && (status == "transaction.mempool" || status == "transaction.confirmed")
        let needsRefund = pushedSwap.swapDirection == .onchainToLightning && (status == "invoice.failedToPay" || status == "transaction.lockupFailed")
        
        var message = Language.getWord(withID: "earlierswapstatus")
            .replacingOccurrences(of: "<amount>", with: "\(pushedSwap.satoshisAmount)".addSpaces())
            .replacingOccurrences(of: "<status>", with: status.userFriendlyStatus(direction: pushedSwap.swapDirection))
        if needsClaim || needsRefund {
            message += " " + Language.getWord(withID: "earlierswapaction")
        }
        self.showAlert(title: Language.getWord(withID: "earlierswapupdate"), message: message, buttons: [.dismiss(Language.getWord(withID: "okay"))])
    }
    
    func swapIsOnScreen(boltzID: String?) -> Bool {
        guard let boltzID else { return false }
        let swapVC = self.swapVC
        var shownIDs = [swapVC?.thisSwap?.boltzID, swapVC?.swapStatusVC?.thisSwap?.boltzID]
        if let statusVC = self.homeVC?.swapStatusVC, statusVC.presentingViewController != nil || statusVC.parent != nil {
            shownIDs.append(statusVC.thisSwap?.boltzID)
        }
        return shownIDs.contains(boltzID)
    }
    
    func presentSwapStatus() {
        guard let homeVC = self.homeVC else { return }
        
        if let statusVC = homeVC.swapStatusVC {
            guard statusVC.presentingViewController == nil, statusVC.parent == nil else { return }
            
            // Reopen existing SwapStatusVC, but only if it shows the latest swap.
            if let latestID = CacheManager.getLatestSwap()?.boltzID, statusVC.thisSwap?.boltzID == latestID {
                homeVC.present(statusVC, animated: true)
                return
            }
        }
        
        // Build a SwapStatusVC for the latest swap.
        homeVC.performSegue(withIdentifier: "HomeToSwapStatus", sender: homeVC)
    }
    
    // Tapping the swap Live Activity (Dynamic Island / Lock Screen) routes here.
    @objc func openSwapStatus() {
        DispatchQueue.main.async {
            // The swap screen carries amounts, so it waits for the PIN.
            guard self.userHasSignedIn else {
                Log.info("openSwapStatus while locked. Deferring until the PIN is entered.")
                self.deferUntilSignIn { [weak self] in self?.openSwapStatus() }
                return
            }
            
            guard CacheManager.getLatestSwap() != nil else { return }
            
            if let swapVC = self.swapVC {
                // Already on screen — presented modally, or embedded as a child of
                // the swap flow. In either case there's nothing to do; only present
                // it when it's free-standing (presenting a parented VC would crash
                // with "already has a parent").
                guard swapVC.presentingViewController == nil, swapVC.parent == nil else { return }
                self.present(swapVC, animated: true)
            } else {
                self.presentSwapStatus()
            }
        }
    }
    
    // Tapping the swap Live Activity during its final leg routes here.
    @objc func resumeSwapPayment() {
        Log.info("resumeSwapPayment: Live Activity tap → routing to incoming-HTLC handling.")
        UserDefaults.standard.removeObject(forKey: "pendingSwapResume")
        DispatchQueue.main.async {
            self.handleHTLCNotification()
        }
    }
    
    func handleChannelFullWithSwapSuggestion(message: String, suggestedAmount: String, notificationId: String) {
        // Store the notification data for later use after swap
        self.pendingNotificationId = notificationId
        self.pendingSuggestedSwapAmount = Int(suggestedAmount) ?? 50000
        
        // Show alert with swap suggestion
        let recommendationMessage = Language.getWord(withID: "channelfullswaprecommendation").replacingOccurrences(of: "<amount>", with: suggestedAmount)
        self.showAlert(
            title: Language.getWord(withID: "insufficientfunds"),
            message: "\(message)\n\n\(recommendationMessage)",
            buttons: [.action(Language.getWord(withID: "receiveonchain")) { self.receiveOnchainForNotification() }, .action(Language.getWord(withID: "swapandreceiveinstantly")) { self.lightningNotification = nil; self.swapAndPayForNotification() }])
    }
    
    func receiveOnchainForNotification() {
        
        // The alert can outlive a lock, so this choice waits for the PIN.
        guard self.userHasSignedIn else {
            Log.info("receiveOnchainForNotification while locked. Deferring until the PIN is entered.")
            self.deferredPayoutChoice = { [weak self] in self?.receiveOnchainForNotification() }
            return
        }
        
        guard !self.payoutIsAlreadyRunning() else { return }
        
        guard let notificationId = self.pendingNotificationId else {
            Log.info("ERROR: No pending notification ID for on-chain payout")
            return
        }
        
        guard !self.walletIsBeingRemoved, !self.payoutIsAnswered(notificationId) else {
            Log.info("Payout already answered, or the wallet is being removed; not requesting it on-chain.")
            return
        }
        
        // Show loading state
        self.isHandlingPayout = true
        self.showLoading(id: TestID.Loading.receivingPayment, message: Language.getWord(withID: "receivingpayment"))
        
        // Get pubkey
        var pubkey = String()
        if let pubkeyString = BitcoinManager.shared.nodeId() {
            pubkey = pubkeyString
        } else {
            self.hideLoading()
            self.isHandlingPayout = false
            self.showAlert(
                title: Language.getWord(withID: "error"),
                message: Language.getWord(withID: "onchainpayoutfail").replacingOccurrences(of: "<message>", with: Language.getWord(withID: "walletnotsynced")),
                buttons: [.dismiss(Language.getWord(withID: "okay"))])
            return
        }
        
        Task {
            do {
                let signature = try await BitcoinManager.shared.signMessage(message: notificationId)
                
                let response = try await BittrService.shared.markTransactionAsOnchain(
                    notificationId: notificationId,
                    signature: signature,
                    pubkey: pubkey
                )
                
                Log.info("On-chain payout marked successfully.")
                Log.debug("Payout response: \(response)")
                
                DispatchQueue.main.async {
                    self.hideLoading()
                    self.isHandlingPayout = false
                    self.rememberAnsweredPayout(notificationId)
                    self.showAlert(
                        title: Language.getWord(withID: "onchainpayoutscheduled"),
                        message: Language.getWord(withID: "onchainpayoutscheduled2"),
                        buttons: [.dismiss(Language.getWord(withID: "okay"))])
                    
                    // Clear pending data
                    self.pendingNotificationId = nil
                    self.pendingSuggestedSwapAmount = 0
                }
                
            } catch {
                Log.info("ERROR: Failed to mark transaction as on-chain: \(error)")
                DispatchQueue.main.async {
                    SentryManager.capture(error, context: "HandlePaymentNotification row 637")
                    self.hideLoading()
                    self.isHandlingPayout = false
                    self.showAlert(
                        title: Language.getWord(withID: "error"),
                        message: Language.getWord(withID: "onchainpayoutfail").replacingOccurrences(of: "<message>", with: error.localizedDescription),
                        buttons: [.dismiss(Language.getWord(withID: "okay"))])
                }
            }
        }
    }
    
    func swapAndPayForNotification() {
        // Navigate to swap screen using existing pattern
        // Use the stored suggested swap amount
        Log.info("swapAndPayForNotification called.")
        
        // The alert can outlive a lock, so the swap screen waits for the PIN.
        guard self.userHasSignedIn else {
            Log.info("swapAndPayForNotification while locked. Deferring until the PIN is entered.")
            self.deferredPayoutChoice = { [weak self] in self?.swapAndPayForNotification() }
            return
        }
        
        // The swap needs the on-chain wallet, which starts after the sync.
        guard self.walletHasSynced else {
            Log.info("swapAndPayForNotification before the sync. Deferring until it has finished.")
            self.deferredPayoutChoice = { [weak self] in self?.swapAndPayForNotification() }
            self.showLoading(id: TestID.Loading.syncingWallet, message: Language.getWord(withID: "syncingwallet3"))
            return
        }
        if self.syncingCardIsUp() { self.hideLoading() }
        
        guard let notificationId = self.pendingNotificationId, !self.payoutIsAnswered(notificationId) else {
            Log.info("This payout is no longer waiting; not opening the swap.")
            return
        }
        
        self.performSegue(withIdentifier: "CoreToSwap", sender: self)
    }

}
