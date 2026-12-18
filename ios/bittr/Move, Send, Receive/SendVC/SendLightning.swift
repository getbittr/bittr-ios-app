//
//  SendLightning.swift
//  bittr
//
//  Created by Tom Melters on 02/07/2024.
//

import UIKit
import LDKNode
import CodeScanner
import AVFoundation

extension SendViewController {
    
    func getSatoshisFrom(enteredAmount:String) -> Int? {
        
        switch self.selectedCurrency {
        case .satoshis: return enteredAmount.parsedUserAmount(allowingFraction: false)?.satoshis()
        case .bitcoin: return enteredAmount.parsedUserAmount()?.satoshisFromBitcoin()
        case .currency:
            let bitcoinValue = BitcoinManager.shared.bittrWallet.getCorrectBitcoinValue()
            let rate = Decimal(Double(bitcoinValue.currentValue))
            if let fiatAmount = enteredAmount.parsedUserAmount(), rate > 0 {
                return (fiatAmount / rate).satoshisFromBitcoin()
            } else {
                return nil
            }
        }
    }
    
    func checkSendLightning() {
        // Recognize any pending LNURL invoice/note up front.
        let lnurlInvoice = self.pendingLnurlInvoice
        self.pendingLnurlInvoice = nil
        if lnurlInvoice == nil { self.pendingLnurlNote = nil }
        
        guard self.checkInternetConnection() else { return }
        
        // Check invoice field.
        guard let enteredInvoice = lnurlInvoice ?? self.toTextField.text?.trimmingCharacters(in: .whitespacesAndNewlines), !enteredInvoice.isEmpty else {
            self.showAlert(title: Language.getWord(withID: "oops"), message: Language.getWord(withID: "pleaseenteraddressorinvoice"), buttons: [.dismiss(Language.getWord(withID: "okay"))])
            return
        }
        
        // Check for LNURL
        if enteredInvoice.lowercased().isValidEmail() || enteredInvoice.lowercased().hasPrefix("lnurl") {
            self.handleLNURL(code: enteredInvoice.lud17URL() != nil ? enteredInvoice : enteredInvoice.lowercased())
            return
        }
        
        // Show entered LNURL in ConfirmSendVC if needed.
        let typedAddress = (self.toTextField.text ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        let typedIsLightningAddress = typedAddress.isValidEmail() || typedAddress.lowercased().hasPrefix("lnurl")
        let confirmLnurlEmail = (lnurlInvoice != nil && typedIsLightningAddress) ? typedAddress : nil
        
        // Get invoice amount.
        let satoshisAmount:Int
        var maximumRoutingFeesSat:Int?
        if let parsedInvoice = enteredInvoice.bolt11Invoice() {
            // Reject an invoice for a different network.
            let invoiceMatchesNetwork: Bool
            switch (EnvironmentConfig.ldkNetwork, parsedInvoice.currency()) {
            case (.bitcoin, .bitcoin), (.testnet, .bitcoinTestnet), (.regtest, .regtest), (.signet, .signet):
                invoiceMatchesNetwork = true
            default:
                invoiceMatchesNetwork = false
            }
            guard invoiceMatchesNetwork else {
                self.showAlert(title: Language.getWord(withID: "oops"), message: Language.getWord(withID: "wrongnetworkinvoice"), buttons: [.dismiss(Language.getWord(withID: "okay"))])
                return
            }
            
            // Reject paying ourselves.
            if let ourNodeId = BitcoinManager.shared.nodeId(),
               parsedInvoice.recoverPayeePubKey().lowercased() == ourNodeId.lowercased() {
                self.showAlert(title: Language.getWord(withID: "oops"), message: Language.getWord(withID: "cannotpayself"), buttons: [.dismiss(Language.getWord(withID: "okay"))])
                return
            }
            
            // Valid invoice.
            if let invoiceAmountMilli = parsedInvoice.amountMilliSatoshis() {
                // Normal invoice.
                satoshisAmount = Int(invoiceAmountMilli)/1000
                maximumRoutingFeesSat = enteredInvoice.getLightningFeesInSatoshis()
            } else {
                // Zero invoice, needs amount.
                guard let enteredAmount = self.amountTextField.text?.trimmingCharacters(in: .whitespacesAndNewlines), !enteredAmount.isEmpty, let parsedSatoshis = self.getSatoshisFrom(enteredAmount: enteredAmount), parsedSatoshis > 0 else {
                    // No amount has been entered.
                    self.showAlert(id: TestID.Alert.amountMissing, title: Language.getWord(withID: "invoice"), message: Language.getWord(withID: "amountmissing"), buttons: [.dismiss(Language.getWord(withID: "okay"))])
                    return
                }
                satoshisAmount = parsedSatoshis
                maximumRoutingFeesSat = enteredInvoice.getLightningFeesInSatoshis(amountMsat: UInt64(satoshisAmount*1000))
            }
        } else if enteredInvoice.bolt12Offer() != nil {
            // BOLT12 offers aren't supported yet — reject them up front.
            self.showAlert(title: Language.getWord(withID: "oops"), message: Language.getWord(withID: "bolt12notsupported"), buttons: [.dismiss(Language.getWord(withID: "okay"))])
            return
        } else if let onchainAddress = enteredInvoice.asBitcoinAddress() {
            // Not an invoice/offer/LNURL but a valid on-chain address.
            self.toTextField.text = onchainAddress
            self.onchainOrLightning = .onchain
            self.updateLabels()
            self.checkSendOnchain()
            return
        } else {
            // Not a recognisable invoice, offer, LNURL or on-chain address.
            self.showAlert(title: Language.getWord(withID: "oops"), message: Language.getWord(withID: "invalidinvoice2").replacingOccurrences(of: "<invoice>", with: enteredInvoice), buttons: [.dismiss(Language.getWord(withID: "okay"))])
            return
        }
        
        guard let maximumRoutingFeesSat else {
            self.showAlert(title: Language.getWord(withID: "oops"), message: Language.getWord(withID: "invalidinvoice2").replacingOccurrences(of: "<invoice>", with: enteredInvoice), buttons: [.dismiss(Language.getWord(withID: "okay"))])
            return
        }
        
        // Check if we have sufficient Lightning balance.
        let availableLightningBalance = (BitcoinManager.shared.bittrWallet.lightningChannels.getActiveChannel()?.outboundCapacityMsat ?? 0)/1000
        guard satoshisAmount <= availableLightningBalance else {
            // Insufficient Lightning balance — see if an onchain swap can cover it.
            self.checkAvailableOnchainBalance(invoiceAmount: satoshisAmount, availableLightningBalance: availableLightningBalance, invoiceText: enteredInvoice)
            return
        }
        
        // Set fields
        let enteredAmount = self.amountTextField.text ?? ""
        if enteredAmount != self.filledInAmount, self.getSatoshisFrom(enteredAmount: enteredAmount) == satoshisAmount {
            // A typed amount stays the user's own.
            self.amountTextField.text = "\(satoshisAmount)"
            self.filledInAmount = nil
        } else {
            self.fillInAmount("\(satoshisAmount)")
        }
        self.btcLabel.text = "Sats"
        self.selectedCurrency = .satoshis
        
        // Slide to ConfirmSendVC
        guard let confirmVC = self.getConfirmView() else { return }
        confirmVC.setLightningLabels(
            invoice: enteredInvoice,
            satoshisAmount: satoshisAmount,
            lnurlEmail: confirmLnurlEmail,
            lightningFees: maximumRoutingFeesSat
        )
        self.slideFromSendToConfirm()
    }
    
    func checkAvailableOnchainBalance(invoiceAmount:Int, availableLightningBalance:UInt64, invoiceText:String?) {
        
        let availableOnchainBalance = BitcoinManager.shared.bittrWallet.satoshisOnchain ?? 0
        if availableOnchainBalance >= invoiceAmount {
            // Suggest swap to Lightning
            self.showAlert(
                title: Language.getWord(withID: "insufficientfunds"),
                message: Language.getWord(withID: "lightninginsufficientfunds").replacingOccurrences(of: "<amount>", with: String(availableLightningBalance).addSpaces()) + "\n\n" + Language.getWord(withID: "swapinsufficientfunds").replacingOccurrences(of: "<amount>", with: "\(availableOnchainBalance)".addSpaces()),
                buttons: [.dismiss(Language.getWord(withID: "cancel")), .action(Language.getWord(withID: "swapandpay")) { self.swapAndPayLightning() }])
            // Store the invoice for the swap
            self.pendingLightningInvoice = invoiceText!
        } else {
            // Insufficient funds in both Lightning and onchain
            self.showAlert(title: Language.getWord(withID: "insufficientfunds"), message: Language.getWord(withID: "lightninginsufficientfunds").replacingOccurrences(of: "<amount>", with: "\(availableLightningBalance)".addSpaces()), buttons: [.dismiss(Language.getWord(withID: "okay"))])
        }
    }
    
}

extension UIViewController {
    
    // A payment's result alert, which follows the result out of a closed Send.
    func showResultAlert(id:String? = nil, title:String, message:String, buttons:[AlertButton]) {
        guard let confirmSendVC = self as? ConfirmSendViewController else {
            return self.showAlert(id: id, title: title, message: message, buttons: buttons)
        }
        confirmSendVC.afterDismissalsEnd {
            guard let coreVC = confirmSendVC.coreVC else {
                confirmSendVC.resultPresenter?.showAlert(id: id, title: title, message: message, buttons: buttons)
                return
            }
            coreVC.resultAlertsInLine.append {
                guard let presenter = confirmSendVC.resultPresenter else {
                    // The wallet is locked, so the result waits for the PIN.
                    coreVC.deferUntilSignIn {
                        confirmSendVC.showResultAlert(id: id, title: title, message: message, buttons: buttons)
                    }
                    return coreVC.showNextResultAlert()
                }
                coreVC.resultAlertHost = presenter
                presenter.showAlert(id: id, title: title, message: message, buttons: buttons) {
                    coreVC.resultAlertHost = nil
                    coreVC.showNextResultAlert()
                }
            }
            coreVC.showNextResultAlert()
        }
    }
    
    func performLightningPayment(
        invoiceText:String,
        satoshisAmount:Int
    ) {
        let invoiceText = invoiceText.components(separatedBy: .whitespacesAndNewlines).joined()
        
        // Identify originating view controller.
        let confirmSendVC = self as? ConfirmSendViewController
        let swapVC = self as? SwapViewController
        
        // Animate ConfirmSendVC.
        confirmSendVC?.confirmLabel.alpha = 0
        confirmSendVC?.confirmSpinner.startAnimating()
        
        Task {
            // Check peer connection.
            guard isConnectedToPeer() else {
                // Not connected to peer.
                if await BitcoinManager.shared.didEstablishPeerConnection() {
                    // Did reconnect.
                    Log.info("Did reconnect to peer.")
                    DispatchQueue.main.async {
                        self.performLightningPayment(invoiceText: invoiceText, satoshisAmount: satoshisAmount)
                    }
                } else {
                    // Can't reconnect.
                    Log.info("Could not reconnect to peer.")
                    DispatchQueue.main.async {
                        confirmSendVC?.confirmLabel.alpha = 1
                        confirmSendVC?.confirmSpinner.stopAnimating()
                        let showNotConnected = {
                            // Connecting would retry a payment whose Send was closed.
                            let connect:[AlertButton] = confirmSendVC?.sendIsClosed == true ? [] : [.action(Language.getWord(withID: "connect")) { self.performLightningPayment(invoiceText: invoiceText, satoshisAmount: satoshisAmount) }]
                            self.showResultAlert(title: Language.getWord(withID: "bittrpeer"), message: Language.getWord(withID: "bittrpeer3"), buttons: [.dismiss(Language.getWord(withID: "close"))] + connect)
                        }
                        if let confirmSendVC {
                            confirmSendVC.afterDismissalsEnd(showNotConnected)
                        } else {
                            showNotConnected()
                        }
                        SentryManager.countMetric("lightning.payment.failure.peerUnreachable")
                    }
                }
                return
            }
            // Is connected to peer.
            
            Log.debug("Invoice text: " + invoiceText)
            
            do {
                if invoiceText.bolt12Offer() != nil {
                    Log.info("Reject BOLT12 payment.")
                    DispatchQueue.main.async {
                        confirmSendVC?.confirmLabel.alpha = 1
                        confirmSendVC?.confirmSpinner.stopAnimating()
                        self.showResultAlert(title: Language.getWord(withID: "oops"), message: Language.getWord(withID: "bolt12notsupported"), buttons: [.action(Language.getWord(withID: "okay"), {
                            confirmSendVC?.sendVC?.slideFromConfirmToSend()
                        })])
                    }
                } else {
                    Log.info("Perform BOLT11 payment.")
                    let invoice = try Bolt11Invoice.fromStr(invoiceStr: invoiceText)
                    
                    // Check invoice type.
                    if invoice.amountMilliSatoshis() == nil {
                        Log.info("Perform sendZeroAmountPayment.")
                        let _ = try BitcoinManager.shared.sendZeroAmountPayment(invoice: invoice, amount: satoshisAmount)
                    } else {
                        Log.info("Perform sendPayment.")
                        let paymentHash = try BitcoinManager.shared.sendPayment(invoice: invoice)
                        if swapVC?.swapStatusVC != nil {
                            SwapManager.didReceivePaymentHash(paymentHash, swapVC: swapVC!.swapStatusVC!)
                        }
                    }
                }
            } catch {
                Log.info("LDKnode is running: \(BitcoinManager.shared.status()?.isRunning ?? false)")
                Log.info("Peer is connected: \(isConnectedToPeer())")
                Log.info("Channel isUsable: \(BitcoinManager.shared.listChannels().getActiveChannel()?.isUsable ?? false)")
                Log.info("Channel isChannelReady: \(BitcoinManager.shared.listChannels().getActiveChannel()?.isChannelReady ?? false)")
                let errorMessage:String = {
                    if let nodeError = error as? NodeError {
                        return "\(handleNodeError(nodeError).detail)"
                    } else {
                        return error.localizedDescription
                    }
                }()
                DispatchQueue.main.async {
                    // Show alert.
                    self.showResultAlert(title: Language.getWord(withID: "unexpectederror"), message: Language.getWord(withID: "failedinvoicepayment1").replacingOccurrences(of: "<message>", with: errorMessage), buttons: [.dismiss(Language.getWord(withID: "okay"))])
                    
                    // Slide back from ConfirmSendVC to SendVC.
                    confirmSendVC?.confirmLabel.alpha = 1
                    confirmSendVC?.confirmSpinner.stopAnimating()
                    confirmSendVC?.sendVC?.slideFromConfirmToSend()
                    
                    // Count Sentry metrics.
                    if swapVC != nil { SentryManager.countMetric("swap.lightningtoonchain.failed") }
                    SentryManager.countMetric("lightning.payment.failure.\(error.paymentFailureReason)")
                    
                    // Capture Sentry error.
                    SentryManager.capture(error, context: "SendLightning row 233")
                }
            }
        }
    }
    
    func swapAndPayLightning() {
        // Navigate to swap screen with the pending invoice using existing segue pattern
        let sendVC = self as? SendViewController
        guard let coreVC = sendVC?.coreVC else { return }
        
        // Get and clear pending invoice.
        let pendingInvoice = sendVC?.pendingLightningInvoice ?? ""
        sendVC?.pendingLightningInvoice = ""
        
        // First dismiss the current view controller
        self.dismiss(animated: true) {
            // Then navigate through the existing segue pattern
            coreVC.isFromLightningPayment = true
            coreVC.pendingLightningInvoice = pendingInvoice
            coreVC.performSegue(withIdentifier: "CoreToSwap", sender: coreVC)
        }
    }
    
    func addNewPaymentToTable(thisPayment:PaymentDetails) {
        
        // Set view controllers.
        let sendVC = self as? SendViewController
        let receiveVC = self as? ReceiveViewController
        let swapVC = self as? SwapViewController
        
        // Cache invoice note, before resetFields clears it.
        if let pendingLnurlNote = sendVC?.pendingLnurlNote {
            CacheManager.storeTransactionNote(txid: thisPayment.kind.transactionID ?? thisPayment.id, note: pendingLnurlNote)
            sendVC?.pendingLnurlNote = nil
        }
        
        // Update views.
        sendVC?.nextLabel.alpha = 1
        sendVC?.arrowIcon.alpha = 1
        sendVC?.nextSpinner.stopAnimating()
        sendVC?.confirmSendVC?.confirmLabel.alpha = 1
        sendVC?.confirmSendVC?.confirmSpinner.stopAnimating()
        sendVC?.resetFields()
        sendVC?.slideFromConfirmToSend()
        
        // Create transaction.
        let newTransaction = thisPayment.createTransaction(bittrTransactions: nil)
        
        // Add invoice to Transactions table.
        sendVC?.completedTransaction = newTransaction
        receiveVC?.completedTransaction = newTransaction
        
        if newTransaction.isLightning {
            // Add lightning payment manually.
            CacheManager.storeLightningTransaction(newTransaction)
            (sendVC?.coreVC?.homeVC ?? receiveVC?.coreVC?.homeVC ?? swapVC?.homeVC)?.addLightningTransaction(thisTransaction: newTransaction, paymentDetails: thisPayment)
        } else {
            // Light sync LDK Node for onchain payments.
            BitcoinManager.shared.lightSync() { _ in }
        }
        
        // Don't auto-open the TransactionVC for a swap's own lightning payment.
        if !newTransaction.isSwap, !newTransaction.isSwapPayment {
            sendVC?.performSegue(withIdentifier: "SendToTransaction", sender: self)
            receiveVC?.performSegue(withIdentifier: "ReceiveToTransaction", sender: self)
        }
    }
}
