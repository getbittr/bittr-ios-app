//
//  SendOnchain.swift
//  bittr
//
//  Created by Tom Melters on 02/07/2024.
//

import UIKit
import LDKNode
import BitcoinDevKit
import CodeScanner
import AVFoundation

extension SendViewController {
    
    func checkSendOnchain() {
        guard self.checkInternetConnection() else { return }
            
        // Check address.
        guard let typedAddress = self.toTextField.text?.trimmingCharacters(in: .whitespacesAndNewlines), !typedAddress.isEmpty else {
            self.showAlert(title: Language.getWord(withID: "oops"), message: Language.getWord(withID: "pleaseenteraddressorinvoice"), buttons: [.dismiss(Language.getWord(withID: "okay"))])
            return
        }
        
        // Check for any lightning address.
        if typedAddress.lowercased().hasPrefix("lnurl") || typedAddress.lowercased().isValidEmail()
            || typedAddress.bolt11Invoice() != nil || typedAddress.bolt12Offer() != nil {
            self.onchainOrLightning = .lightning
            self.updateLabels()
            self.checkSendLightning()
            return
        }
        
        // A typed address is sent and shown as a scanned one is.
        guard let enteredAddress = typedAddress.asBitcoinAddress() else {
            self.showAlert(title: Language.getWord(withID: "nobitcoinaddressfound"), message: Language.getWord(withID: "pleasescan"), buttons: [.dismiss(Language.getWord(withID: "okay"))])
            return
        }
        if enteredAddress != typedAddress { self.toTextField.text = enteredAddress }
        
        // A genuine onchain send is never an LNURL payment: drop any LNURL state left over.
        self.pendingLnurlInvoice = nil
        self.pendingLnurlNote = nil
        
        // Check amount.
        guard let enteredAmount = self.amountTextField.text?.trimmingCharacters(in: .whitespacesAndNewlines), !enteredAmount.isEmpty else {
            self.showAlert(title: Language.getWord(withID: "oops"), message: Language.getWord(withID: "pleaseenteramount"), buttons: [.dismiss(Language.getWord(withID: "okay"))])
            return
        }
        
        // Convert the entered amount to satoshis.
        guard var enteredSatoshis = self.getSatoshisFrom(enteredAmount: enteredAmount) else { return }
        guard enteredSatoshis > 0 else {
            self.showAlert(title: Language.getWord(withID: "oops"), message: Language.getWord(withID: "pleaseenteramount"), buttons: [.dismiss(Language.getWord(withID: "okay"))])
            return
        }
        
        // Check balance.
        guard enteredSatoshis <= (BitcoinManager.shared.bittrWallet.satoshisOnchainSpendable ?? 0) else {
            Log.info("Insufficient onchain balance.")
            Log.info("Check if we have sufficient Lightning balance for a swap.")
            
            let availableLightningBalance = (BitcoinManager.shared.bittrWallet.lightningChannels.getActiveChannel()?.outboundCapacityMsat ?? 0)/1000
            
            if availableLightningBalance >= enteredSatoshis {
                Log.info("Offering Lightning swap option.")
                
                // Store the address for the swap
                self.pendingOnchainAddress = enteredAddress
                self.pendingOnchainAmount = enteredSatoshis
                self.showAlert(
                    title: Language.getWord(withID: "insufficientfunds"),
                    message: Language.getWord(withID: "onchaininsufficientfunds").replacingOccurrences(of: "<amount>", with: String(BitcoinManager.shared.bittrWallet.satoshisOnchain).addSpaces()) + "\n\n" + Language.getWord(withID: "swapinsufficientfundslightning").replacingOccurrences(of: "<amount>", with: "\(availableLightningBalance)".addSpaces()),
                    buttons: [.action(Language.getWord(withID: "cancel")) { self.cancelSwapOffer() }, .action(Language.getWord(withID: "swapandpay")) { self.swapAndPayOnchain() }])
                
            } else {
                Log.info("Lightning balance insufficient, showing regular insufficient funds message.")
                self.showAlert(title: Language.getWord(withID: "oops"), message: Language.getWord(withID: "spendablebalance"), buttons: [.dismiss(Language.getWord(withID: "okay"))])
            }
            return
        }
        Log.info("Sufficient onchain balance.")
        
        // Start button animation.
        self.nextLabel.alpha = 0
        self.arrowIcon.alpha = 0
        self.nextSpinner.startAnimating()
        
        // Create transaction.
        Task {
            guard let feeEstimates = await BitcoinManager.shared.getFeeEstimates() else {
                DispatchQueue.main.async {
                    self.nextLabel.alpha = 1
                    self.arrowIcon.alpha = 1
                    self.nextSpinner.stopAnimating()
                    self.showAlert(title: Language.getWord(withID: "oops"), message: "\(Language.getWord(withID: "cannotproceed")). Error: Couldn't fetch recommended fees.", buttons: [.dismiss(Language.getWord(withID: "okay"))])
                }
                return
            }
            
            // Check the maximum sendable onchain amount.
            let drain = try? BitcoinManager.shared.maximumSendableOnchainDrain(toAddress: enteredAddress, satPerVb: feeEstimates.hour.wholeSatPerVb)
            
            // Check whether user tapped their available funds.
            if let quotedMaximum = self.maximumSendableOnchainSats, enteredSatoshis == quotedMaximum {
                // The entered amount matches the maximum sendable onchain funds.
                self.didTapAvailable = true
            }
            
            // Check whether the user intends to empty their onchain funds.
            var isSendingMaximum = false
            var drainTotalSats:Int? = nil
            if let drain, self.didTapAvailable || enteredSatoshis == Int(drain.sendableSats) {
                // User tapped Send All, or manually entered the exact Send All amount.
                enteredSatoshis = Int(drain.sendableSats)
                drainTotalSats = Int(drain.sendableSats + drain.feeSats)
                isSendingMaximum = true
            } else if let drain, enteredSatoshis > Int(drain.sendableSats) {
                // User manually entered an amount higher than Send All.
                let shortfall = enteredSatoshis - Int(drain.sendableSats)
                DispatchQueue.main.async {
                    self.nextLabel.alpha = 1
                    self.arrowIcon.alpha = 1
                    self.nextSpinner.stopAnimating()
                    self.showAlert(title: Language.getWord(withID: "oops"), message: Language.getWord(withID: "InsufficientFunds").replacingOccurrences(of: "<less>", with: "\(shortfall)".addSpaces()), buttons: [.dismiss(Language.getWord(withID: "okay"))])
                }
                return
            }
            
            // Get transaction size.
            let size:UInt64
            do {
                if isSendingMaximum, let drain {
                    size = drain.vsize
                } else {
                    size = try BitcoinManager.shared.getSize(address: enteredAddress, amountSats: enteredSatoshis, selectedVbyte: feeEstimates.hour)
                }
            } catch {
                Log.info("Error: \(error.localizedDescription)")
                
                // Generate error message.
                var friendlyMessage: String?
                var sendToSentry = true
                if let bdkError = error as? BitcoinDevKit.CreateTxError {
                    friendlyMessage = bdkError.consumerFriendlyMessage()
                    if case .CoinSelection = bdkError { sendToSentry = false }
                } else if let bdkError = error as? BitcoinDevKit.AddressParseError {
                    friendlyMessage = bdkError.consumerFriendlyMessage()
                    sendToSentry = false
                }
                
                let message = friendlyMessage ?? (Language.getWord(withID: "cannotproceed") + ".")
                
                // Show alert.
                DispatchQueue.main.async {
                    self.nextLabel.alpha = 1
                    self.arrowIcon.alpha = 1
                    self.nextSpinner.stopAnimating()
                    self.showAlert(title: Language.getWord(withID: "oops"), message: message, buttons: [.dismiss(Language.getWord(withID: "okay"))])
                    if sendToSentry {
                        SentryManager.capture(error, context: "SendOnchain row 167")
                    }
                }
                return
            }
            
            // Animation from main view to confirm view.
            DispatchQueue.main.async {
                guard let confirmVC = self.getConfirmView() else { return }
                self.nextLabel.alpha = 1
                self.arrowIcon.alpha = 1
                self.nextSpinner.stopAnimating()
                
                confirmVC.setOnchainLabels(
                    address: enteredAddress,
                    satoshisAmount: enteredSatoshis,
                    onchainTxSize: Double(size),
                    feeEstimates: feeEstimates,
                    isSendingMaximum: isSendingMaximum,
                    drainTotalSats: drainTotalSats
                )
                self.slideFromSendToConfirm()
            }
        }
    }
    
    func cancelSwapOffer() {
        // Clear the pending data when user cancels the swap offer
        self.pendingOnchainAddress = ""
        self.pendingOnchainAmount = 0
        // Also clear the amount field to make it obvious this is cancelled
        self.amountTextField.text = ""
    }
    
    func swapAndPayOnchain() {
        Log.info("swapAndPayOnchain called.")
        self.performSegue(withIdentifier: "SendToSwap", sender: self)
    }
}

extension ConfirmSendViewController {
    
    func proceedWithOnchainConfirmation() {

        guard let onchainTxSize = self.onchainTxSize,
              let satoshisAmount = self.satoshisAmount,
              let addressOrInvoice = self.addressOrInvoice else { return }

        let feeSatoshis = self.selectedFeeRatePerVb().feeSats(forVsize: onchainTxSize)

        // Double-check transaction details.
        self.showAlert(
            title: Language.getWord(withID: "sendtransaction"),
            message: Language.getWord(withID: "sendconfirmation")
                .replacingOccurrences(of: "<amount>", with: "\(satoshisAmount)".addSpaces())
                .replacingOccurrences(of: "<fees>", with: "\(feeSatoshis)".addSpaces())
                .replacingOccurrences(of: "<address>", with: addressOrInvoice),
            buttons: [
                .dismiss(Language.getWord(withID: "cancel")),
                .action(Language.getWord(withID: "confirm")) { self.performOnchainTransaction() }
            ])
    }
    
    func performOnchainTransaction() {
        if self.confirmSpinner.isAnimating { return }
        guard let address = self.addressOrInvoice, let amountSats = self.satoshisAmount else { return }
        let isSendingMaximum = self.isSendingMaximum
        
        // Start spinner.
        self.confirmLabel.alpha = 0
        self.confirmSpinner.startAnimating()
        
        // Get fees (minimum 1 sat/Vbyte).
        let feeRateSatVb = self.selectedFeeRatePerVb().wholeSatPerVb
        
        // Broadcast transaction.
        DispatchQueue.global(qos: .userInitiated).async {
            
            let txid:String
            do {
                if isSendingMaximum {
                    txid = try BitcoinManager.shared.sendAllOnchainPayment(address: address, feeRateSatVb: feeRateSatVb)
                } else {
                    txid = try BitcoinManager.shared.sendOnchainPayment(address: address, amountSats: UInt64(amountSats), feeRateSatVb: feeRateSatVb)
                }
            } catch {
                Log.info("Transaction error: \(error.localizedDescription)")
                // Unwrap LDKNode errors to their human-readable detail.
                let errorMessage:String = {
                    if let nodeError = error as? NodeError {
                        return "\(handleNodeError(nodeError).detail)"
                    } else {
                        return error.localizedDescription
                    }
                }()
                
                DispatchQueue.main.async {
                    self.confirmLabel.alpha = 1
                    self.confirmSpinner.stopAnimating()
                    self.showResultAlert(id: TestID.Alert.transactionError, title: Language.getWord(withID: "error"), message: Language.getWord(withID: "transactionerror") + ": " + errorMessage, buttons: [.dismiss(Language.getWord(withID: "okay"))])
                    SentryManager.capture(error, context: "SendOnchain row 349")
                    SentryManager.countMetric("onchain.transaction.failure.2")
                }
                return
            }
            Log.debug("Transaction ID: \(txid)")
            
            try? BitcoinManager.shared.syncWallets()
            let payment = BitcoinManager.shared.listPayments().first { $0.kind.transactionID == txid }
            
            DispatchQueue.main.async {
                Log.info("Successful transaction.")
                SentryManager.countMetric("onchain.transaction.success")
                self.confirmLabel.alpha = 1
                self.confirmSpinner.stopAnimating()
                self.newTxId = txid
                
                if let payment = payment {
                    Log.info("Transaction is available. Launch TransactionVC.")
                    self.afterDismissalsEnd {
                        if !self.sendIsClosed {
                            self.sendVC?.addNewPaymentToTable(thisPayment: payment)
                        } else if !self.showTransactionOverHome(payment) {
                            self.showResultAlert(title: Language.getWord(withID: "success"), message: Language.getWord(withID: "transactionsuccess"), buttons: [.action(Language.getWord(withID: "okay")) { self.wrapupOnchainTransaction() }])
                        }
                    }
                } else {
                    Log.info("Transaction not yet available, show alert.")
                    self.showResultAlert(title: Language.getWord(withID: "success"), message: Language.getWord(withID: "transactionsuccess"), buttons: [.action(Language.getWord(withID: "okay")) { self.wrapupOnchainTransaction() }])
                }
            }
        }
    }
    
    // Home can only open the transaction while nothing else is on top of it.
    private func showTransactionOverHome(_ payment:PaymentDetails) -> Bool {
        guard self.resultPresenter === self.coreVC, let homeVC = self.coreVC?.homeVC else { return false }
        BitcoinManager.shared.lightSync() { _ in }
        homeVC.tappedTransaction = payment.createTransaction(bittrTransactions: nil)
        homeVC.performSegue(withIdentifier: "HomeToTransaction", sender: homeVC)
        return true
    }
    
    func wrapupOnchainTransaction() {
        BitcoinManager.shared.lightSync() { _ in }
        self.sendVC?.resetFields()
        self.sendVC?.slideFromConfirmToSend()
    }
}

extension UIViewController {
    
    func getMaximumSendableSats(toAddress:String? = nil, satPerVb:UInt64) -> Int? {
        
        do {
            let sendable = try BitcoinManager.shared.maximumSendableOnchainSats(toAddress: toAddress, satPerVb: satPerVb)
            return Int(sendable)
        } catch {
            Log.info("Could not compute maximum sendable amount: \(error.localizedDescription)")
            
            if let bdkError = error as? BitcoinDevKit.CreateTxError {
                switch bdkError {
                case .CoinSelection, .InsufficientFunds:
                    if BitcoinManager.shared.bittrWallet.satoshisOnchain > 0 {
                        Log.info("BDK looks stale (LDK Node onchain balance: \(BitcoinManager.shared.bittrWallet.satoshisOnchain), BDK rejected the drain).")
                    }
                default:
                    SentryManager.capture(error, context: "getMaximumSendableSats")
                }
            }
            return nil
        }
    }
    
}
