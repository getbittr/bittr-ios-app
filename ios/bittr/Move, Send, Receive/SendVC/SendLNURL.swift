//
//  SendLNURL.swift
//  bittr
//
//  Created by Tom Melters on 17/10/2024.
//

import LNURLDecoder
import UIKit
import CoreImage.CIFilterBuiltins
import CodeScanner
import LDKNode
import P256K
import CryptoKit
import libsecp256k1

extension SendViewController {
    
    func handleLNURLAmountCompletion() {
        Log.info("Will handle LNURL amount completion.")
        
        guard let callback = pendingLNURLCallback,
              let minAmount = pendingLNURLMinAmount,
              let maxAmount = pendingLNURLMaxAmount else {
            Log.info("Information for pending LNURL incomplete.")
            self.stopLNURLSpinner()
            self.showAlert(title: Language.getWord(withID: "lnurl"), message: Language.getWord(withID: "lnurlfail3"), buttons: [.dismiss(Language.getWord(withID: "okay"))])
            return
        }
        
        // Check the entered amount, convert to millisatoshis.
        let amountText = (self.amountTextField.text ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        guard !amountText.isEmpty, let enteredSatoshis = self.getSatoshisFrom(enteredAmount: amountText), enteredSatoshis > 0 else {
            self.stopLNURLSpinner()
            self.showAlert(id: TestID.Alert.amountMissing, title: Language.getWord(withID: "invoice"), message: Language.getWord(withID: "amountmissing"), buttons: [.dismiss(Language.getWord(withID: "okay"))])
            return
        }
        let enteredAmount = enteredSatoshis * 1000
        
        // Validate amount is within range
        if enteredAmount < minAmount || enteredAmount > maxAmount {
            Log.info("Entered amount is not within range of the LNURL limits.")
            let minSats = minAmount / 1000
            let maxSats = maxAmount / 1000
            self.stopLNURLSpinner()
            self.showAlert(title: Language.getWord(withID: "oops"), message: Language.getWord(withID: "lnurlbetween").replacingOccurrences(of: "<min>", with: "\(minSats)").replacingOccurrences(of: "<max>", with: "\(maxSats)"), buttons: [.dismiss(Language.getWord(withID: "okay"))])
            return
        }
        
        // Store description before clearing
        let description = self.pendingLNURLDescription
        let metadata = self.pendingLNURLMetadata
        
        // Clear pending data
        self.pendingLNURLCallback = nil
        self.pendingLNURLDescription = nil
        self.pendingLNURLMetadata = nil
        self.pendingLNURLMinAmount = nil
        self.pendingLNURLMaxAmount = nil
        
        // Send the LNURL payment request
        self.amountTextField.resignFirstResponder()
        self.sendPayRequest(callbackURL: callback, amount: enteredAmount, receivedDescription: description, metadata: metadata)
    }
    
    func handleWithdrawAmountCompletion() {
        guard let callback = pendingWithdrawCallback,
              let k1 = pendingWithdrawK1,
              let minAmount = pendingWithdrawMinAmount,
              let maxAmount = pendingWithdrawMaxAmount,
              let amountText = amountTextField.text,
              !amountText.isEmpty else {
            self.showAlert(title: Language.getWord(withID: "lnurl"), message: Language.getWord(withID: "lnurlfail3"), buttons: [.dismiss(Language.getWord(withID: "okay"))])
            return
        }
        
        // Convert amount to millisatoshis
        guard let enteredSatoshis = amountText.parsedUserAmount(allowingFraction: false)?.satoshis() else {
            self.showAlert(title: Language.getWord(withID: "lnurl"), message: Language.getWord(withID: "lnurlfail3"), buttons: [.dismiss(Language.getWord(withID: "okay"))])
            return
        }
        let enteredAmount = enteredSatoshis * 1000
        
        // Validate amount is within range
        if enteredAmount < minAmount || enteredAmount > maxAmount {
            let minSats = minAmount / 1000
            let maxSats = maxAmount / 1000
            self.showAlert(title: Language.getWord(withID: "oops"), message: Language.getWord(withID: "lnurlbetween").replacingOccurrences(of: "<min>", with: "\(minSats)").replacingOccurrences(of: "<max>", with: "\(maxSats)"), buttons: [.dismiss(Language.getWord(withID: "okay"))])
            return
        }
        
        // Clear pending withdraw data
        self.pendingWithdrawCallback = nil
        self.pendingWithdrawK1 = nil
        self.pendingWithdrawMinAmount = nil
        self.pendingWithdrawMaxAmount = nil
        
        // Send the withdraw request
        self.amountTextField.resignFirstResponder()
        self.sendWithdrawRequest(callbackURL: callback, amount: enteredAmount, k1: k1)
    }
    
    func clearPendingLnurlState() {
        self.pendingLNURLSource = nil
        self.pendingLNURLCallback = nil
        self.pendingLNURLDescription = nil
        self.pendingLNURLMetadata = nil
        self.pendingLNURLMinAmount = nil
        self.pendingLNURLMaxAmount = nil
        self.pendingWithdrawCallback = nil
        self.pendingWithdrawK1 = nil
        self.pendingWithdrawMinAmount = nil
        self.pendingWithdrawMaxAmount = nil
        self.pendingLnurlInvoice = nil
        self.pendingLnurlNote = nil
    }
    
}

extension UIViewController {
    
    func handleLNURL(code:String) {
        
        let sendVC = self as? SendViewController
        sendVC?.pendingLNURLSource = code
        
        sendVC?.startLNURLSpinner()
        
        let decodedOrConstructedURL:String
        if code.isValidEmail() {
            // This is an LNURL email.
            let urlDomain = String(code.split(separator: "@")[1])
            let urlUsername = String(code.split(separator: "@")[0])
            decodedOrConstructedURL = "https://\(urlDomain)/.well-known/lnurlp/\(urlUsername)"
        } else if code.contains("tag=login&k1") {
            decodedOrConstructedURL = code
        } else if let lud17URL = code.lud17URL() {
            decodedOrConstructedURL = lud17URL
        } else {
            do {
                decodedOrConstructedURL = try LNURLDecoder.decode(lnurl: code)
            } catch {
                Log.info("Couldn't decode LNURL. Message: \(error.localizedDescription)")
                DispatchQueue.main.asyncAfter(deadline: .now() + 1) {
                    SentryManager.capture(error, context: "SendLNURL row 126")
                    SentryManager.countMetric("lnurl.api.failure.2")
                    sendVC?.stopLNURLSpinner()
                    self.showAlert(title: Language.getWord(withID: "lnurl"), message: Language.getWord(withID: "lnurlfail3"), buttons: [.dismiss(Language.getWord(withID: "okay"))])
                }
                return
            }
        }
        
        let url = sanitizeLNURLString(decodedOrConstructedURL)
        Log.debug("Decoded url: \(url)")
        
        guard url.isSecureLNURL() else {
            self.rejectInsecureLNURL()
            return
        }
        
        if let urlComponents = URLComponents(string: url), let queryItems = urlComponents.queryItems, let tag = queryItems.first(where: { $0.name == "tag" })?.value, tag == "login", let k1 = queryItems.first(where: { $0.name == "k1" })?.value, let k1Data = Data(hexString: k1), k1Data.count == 32, let callbackURL = URL(string: url) {
            
            let action = queryItems.first(where: { $0.name == "action" })?.value
            
            let request = LNURLAuthRequest(
                callbackURL: callbackURL,
                k1: k1Data,
                action: action
            )
            
            self.showLNURLAuthConfirmation(request)
            return
        }
        
        Task {
            await CallsManager.makeApiCall(url: url, parameters: nil, getOrPost: .get, reportDecodeFailures: false) { result in
                
                DispatchQueue.main.asyncAfter(deadline: .now() + 1) {
                    // Drop the response if the recipient changed while it loaded.
                    if let sendVC, sendVC.pendingLNURLSource != code {
                        sendVC.stopLNURLSpinner()
                        return
                    }
                    switch result {
                    case .success(let actualDataDict):
                        SentryManager.countMetric("lnurl.api.success")
                        guard let receivedTag = actualDataDict["tag"] as? String else {
                            sendVC?.stopLNURLSpinner()
                            self.showAlert(title: Language.getWord(withID: "lnurl"), message: Language.getWord(withID: "lnurlfail4"), buttons: [.dismiss(Language.getWord(withID: "okay"))])
                            return
                        }
                        
                        if receivedTag == "payRequest",
                            let callback = actualDataDict["callback"] as? String,
                            let minSendable = actualDataDict["minSendable"] as? Int,
                            let maxSendable = actualDataDict["maxSendable"] as? Int {

                            self.handlePayRequest(callback: callback, minSendable: minSendable, maxSendable: maxSendable, metadata: actualDataDict["metadata"] as? String)
                        } else if receivedTag == "withdrawRequest",
                            let callback = actualDataDict["callback"] as? String,
                            let k1 = actualDataDict["k1"] as? String,
                            let minWithdrawable = actualDataDict["minWithdrawable"] as? Int,
                            let maxWithdrawable = actualDataDict["maxWithdrawable"] as? Int {

                            self.handleWithdrawRequest(callback: callback, k1: k1, minWithdrawable: minWithdrawable, maxWithdrawable: maxWithdrawable)
                        } else if receivedTag == "login",
                            let receivedCallback = actualDataDict["callback"] as? String,
                            let receivedK1 = actualDataDict["k1"] as? String {
                            let receivedAction = actualDataDict["action"] as? String
                            sendVC?.stopLNURLSpinner()

                            guard receivedCallback.isSecureLNURL() else {
                                self.rejectInsecureLNURL()
                                return
                            }
                            guard let callbackURL = URL(string: receivedCallback), let k1Data = Data(hexString: receivedK1) else { return }

                            let request = LNURLAuthRequest(
                                callbackURL: callbackURL,
                                k1: k1Data,
                                action: receivedAction
                            )

                            self.showLNURLAuthConfirmation(request)
                        } else {
                            sendVC?.stopLNURLSpinner()
                            self.showAlert(title: Language.getWord(withID: "lnurl"), message: Language.getWord(withID: "lnurlfail4"), buttons: [.dismiss(Language.getWord(withID: "okay"))])
                        }
                    case .failure(let error):
                        sendVC?.stopLNURLSpinner()
                        SentryManager.countMetric("lnurl.api.failure.1")
                        Log.info("Error 111: \(error.localizedDescription)")
                        self.showLNURLRequestFailed(error) { self.handleLNURL(code: code) }
                    }
                }
            }
        }
        
        // {"tag":"withdrawRequest","callback":"https://spiritedlizard2.lnbits.com/withdraw/api/v1/lnurl/cb/eKbrKxF2PAi8wNX65ab4HM","k1":"9YxWRdFQFSQngwM2EmuNoh","minWithdrawable":10000,"maxWithdrawable":10000,"defaultDescription":"vouchers","webhook_url":null,"webhook_headers":null,"webhook_body":null}
        
        // {"tag":"payRequest","callback":"https://spiritedlizard2.lnbits.com/lnurlp/api/v1/lnurl/cb/FRV7Uj","minSendable":10000,"maxSendable":10000,"metadata":"[[\"text/plain\", \"Payment to tom\"], [\"text/identifier\", \"tom@spiritedlizard2.lnbits.com\"]]"}
    }
    
    func handlePayRequest(callback:String, minSendable:Int, maxSendable:Int, metadata:String?) {
        let sendVC = self as? SendViewController
        let receivedCallback = callback
        
        guard receivedCallback.isSecureLNURL() else {
            self.rejectInsecureLNURL()
            return
        }
        
        // LUD-06 requires 1 <= minSendable <= maxSendable.
        guard minSendable >= 1, minSendable <= maxSendable else {
            self.rejectInvalidLNURLAmounts()
            return
        }

        // Check if this LNURL contains a description.
        var receivedDescription:String?
        if let receivedMetadata = metadata,
            let metadataData = receivedMetadata.data(using: .utf8),
            let parsedMetadata = try? JSONSerialization.jsonObject(with: metadataData, options: []) as? [[String]] {
            for eachDataPair in parsedMetadata {
                if eachDataPair.count == 2, eachDataPair[0] == "text/plain" {
                    receivedDescription = eachDataPair[1]
                }
            }
        }
        
        if minSendable == maxSendable {
            // One amount on offer, so there is nothing to enter — but the user still has to
            // agree to it. This branch used to go straight to `sendPayRequest`, which meant
            // the only thing standing between a request the wallet did not initiate and a
            // payment of someone else's chosen amount was the nil downcast in
            // `sendPayRequest`. Mirrors the withdraw path below.
            let callbackURL = receivedCallback.replacingOccurrences(of: "\0", with: "").trimmingCharacters(in: .controlCharacters)
            sendVC?.stopLNURLSpinner()

            self.showAlert(title: Language.getWord(withID: "payrequest"), message: Language.getWord(withID: "payrequest1").replacingOccurrences(of: "<payable>", with: "\(minSendable/1000)"), buttons: [.action(Language.getWord(withID: "cancel")) { self.cancelLnurlPay() }, .action(Language.getWord(withID: "confirm")) { self.sendPayRequest(callbackURL: callbackURL, amount: minSendable, receivedDescription: receivedDescription, metadata: metadata) }])
        } else {
            // Min and max are different.
            sendVC?.pendingLNURLCallback = receivedCallback.replacingOccurrences(of: "\0", with: "").trimmingCharacters(in: .controlCharacters)
            sendVC?.pendingLNURLDescription = receivedDescription
            sendVC?.pendingLNURLMetadata = metadata
            sendVC?.pendingLNURLMinAmount = minSendable
            sendVC?.pendingLNURLMaxAmount = maxSendable
            
            // Check whether the user has entered an amount.
            let enteredAmount = (sendVC?.amountTextField.text ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
            if !enteredAmount.isEmpty {
                // Amount has been entered.
                sendVC?.handleLNURLAmountCompletion()
            } else {
                // No amount has been entered.
                sendVC?.stopLNURLSpinner()
                sendVC?.amountTextField.text = ""
                sendVC?.amountTextField.becomeFirstResponder()
            }
        }
    }
    
    func handleWithdrawRequest(callback:String, k1:String, minWithdrawable:Int, maxWithdrawable:Int) {
        let sendVC = self as? SendViewController
        sendVC?.stopLNURLSpinner()
        
        let callbackURL = callback.replacingOccurrences(of: "\0", with: "").trimmingCharacters(in: .controlCharacters)
        guard callbackURL.isSecureLNURL() else {
            self.rejectInsecureLNURL()
            return
        }
        
        // LUD-03 allows a minWithdrawable of 0, but something must be on offer.
        guard minWithdrawable >= 0, minWithdrawable <= maxWithdrawable, maxWithdrawable > 0 else {
            self.rejectInvalidLNURLAmounts()
            return
        }
        
        guard minWithdrawable != maxWithdrawable else {
            // One amount on offer, so there is nothing to enter — just confirm it.
            self.showAlert(title: Language.getWord(withID: "withdrawrequest"), message: Language.getWord(withID: "withdrawrequest3").replacingOccurrences(of: "<withdrawable>", with: "\(minWithdrawable/1000)"), buttons: [.dismiss(Language.getWord(withID: "cancel")), .action(Language.getWord(withID: "confirm")) { self.sendWithdrawRequest(callbackURL: callbackURL, amount: minWithdrawable, k1: k1) }])
            return
        }
        
        self.askForWithdrawAmount(callbackURL: callbackURL, k1: k1, minWithdrawable: minWithdrawable, maxWithdrawable: maxWithdrawable)
    }
    
    func askForWithdrawAmount(callbackURL:String, k1:String, minWithdrawable:Int, maxWithdrawable:Int, note:String? = nil) {
        
        let payableRange = Language.getWord(withID: "withdrawrequest1")
            .replacingOccurrences(of: "<minwithdrawable>", with: "\(minWithdrawable/1000)")
            .replacingOccurrences(of: "<maxwithdrawable>", with: "\(maxWithdrawable/1000)")
        // On a re-prompt after an invalid entry, lead with why we're asking again.
        let message = note.map { "\($0)\n\n\(payableRange)" } ?? payableRange

        self.showTextFieldAlert(id: TestID.Alert.withdrawRequest, title: Language.getWord(withID: "withdrawrequest"), message: message, initialText: "", placeholder: Language.getWord(withID: "amountinsatoshis"), keyboardType: .numberPad, cancelTitle: Language.getWord(withID: "cancel"), saveTitle: Language.getWord(withID: "confirm")) { enteredText in

            // Re-prompt (explaining why) if the entry isn't a positive amount within range.
            guard let enteredSatoshis = enteredText.parsedUserAmount(allowingFraction: false)?.satoshis(), enteredSatoshis > 0 else {
                self.askForWithdrawAmount(callbackURL: callbackURL, k1: k1, minWithdrawable: minWithdrawable, maxWithdrawable: maxWithdrawable, note: Language.getWord(withID: "withdrawoutofrange"))
                return
            }
            
            let amountMsat = enteredSatoshis * 1000
            guard amountMsat >= minWithdrawable, amountMsat <= maxWithdrawable else {
                self.askForWithdrawAmount(callbackURL: callbackURL, k1: k1, minWithdrawable: minWithdrawable, maxWithdrawable: maxWithdrawable, note: Language.getWord(withID: "withdrawoutofrange"))
                return
            }
            
            self.sendWithdrawRequest(callbackURL: callbackURL, amount: amountMsat, k1: k1)
        }
    }
    
    func sendPayRequest(callbackURL:String, amount:Int, receivedDescription:String?, metadata:String?) {
        Log.info("Will send payRequest.")
        
        let sendVC = self as? SendViewController
        let source = sendVC?.pendingLNURLSource
        
        sendVC?.startLNURLSpinner()
        
        let actualUrl = lnurlCallbackURL(callbackURL, adding: ["amount": "\(amount)"])
        
        Task {
            await CallsManager.makeApiCall(url: actualUrl, parameters: nil, getOrPost: .get, reportDecodeFailures: false) { result in
                DispatchQueue.main.async {
                    sendVC?.stopLNURLSpinner()
                    
                    // Drop the invoice if the recipient changed while it loaded.
                    if let sendVC, sendVC.pendingLNURLSource != source {
                        return
                    }
                    
                    switch result {
                    case .success(let actualDataDict):
                        // Check invoice.
                        guard let receivedInvoice = (actualDataDict["pr"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines) else {
                            SentryManager.countMetric("lnurl.pay.failure.2")
                            let errorMessage:String = (actualDataDict["detail"] as? String) ?? "Unexpected error"
                            self.showAlert(title: Language.getWord(withID: "payrequest"), message: "\(Language.getWord(withID: "lnurlfail2")) \(errorMessage)", buttons: [.dismiss(Language.getWord(withID: "okay"))])
                            return
                        }
                        // Invoice received.
                        Log.debug("Invoice: \(receivedInvoice)")
                        
                        // The invoice must be for the requested amount, and a description hash for this service's metadata.
                        guard receivedInvoice.matchesLNURLPayRequest(amountMsat: amount, metadata: metadata) else {
                            Log.info("LNURL invoice doesn't match the pay request.")
                            SentryManager.countMetric("lnurl.pay.failure.3")
                            self.showAlert(title: Language.getWord(withID: "payrequest"), message: Language.getWord(withID: "lnurlinvoicemismatch"), buttons: [.dismiss(Language.getWord(withID: "okay"))])
                            return
                        }
                        SentryManager.countMetric("lnurl.pay.success")
                        
                        // Pay invoice.
                        //
                        // NOTE: `sendVC` being nil here is load-bearing, not incidental.
                        // `handleLNURL` is a `UIViewController` extension, so this same code
                        // also runs on `WebsiteViewController` — where the downcast fails and
                        // the payment silently stops at this line. That is currently the last
                        // thing keeping a page in the in-app WebView from driving a payment.
                        // If you move this onto a shared handler, or make `sendVC` non-nil
                        // from other hosts, put an explicit consent step in front of it first.
                        sendVC?.pendingLnurlInvoice = receivedInvoice
                        sendVC?.pendingLnurlNote = receivedDescription
                        sendVC?.checkSendLightning()
                        
                    case .failure(let error):
                        SentryManager.countMetric("lnurl.pay.failure.1")
                        Log.info("Error: \(error.localizedDescription)")
                        self.showLNURLRequestFailed(error) { self.sendPayRequest(callbackURL: callbackURL, amount: amount, receivedDescription: receivedDescription, metadata: metadata) }
                    }
                }
            }
        }
        
        // {"pr":"lnbc100n1pn3zxhxpp5fmfnccd92qx5e0dnm5ycavywwzgm956cnv29k6cfcdewazmg9swqhp5rn75jx56ah3q0a5dng3aqguxnyyck9638h7rmu39ce2v2nqpdnhscqzzsxqyz5vqsp52whelmgxqldxgnaj9w6p6fp8pe9excjuel9ddsfy32jy6swly5gq9qxpqysgqxpz5j6x6ypvh32acj905u7sa2sz0xwq7s6rxx96u6g7v4axamuu9qnz8uxrax3g9rt5fcw9km89208p47u9rxq9h9jja8hdvlttchfqq5nf4qv","successAction":null,"routes":[],"verify":null}
        // {"detail":"Unable to connect to https://api.getalby.com.","status":"pending"}
    }
    
    func sendWithdrawRequest(callbackURL:String, amount:Int, k1:String) {
        
        let sendVC = self as? SendViewController
        
        sendVC?.startLNURLSpinner()
        
        Task {
            guard let invoice = await BitcoinManager.shared.getInvoice(
                amountMsat: UInt64(amount),
                description: "",
                expirySecs: 3600)
            else {
                DispatchQueue.main.async {
                    sendVC?.stopLNURLSpinner()
                    SentryManager.countMetric("lnurl.withdraw.failure.4")
                    self.showAlert(title: Language.getWord(withID: "unexpectederror"), message: Language.getWord(withID: "invoicecreatefail"), buttons: [.dismiss(Language.getWord(withID: "okay"))])
                }
                return
            }
                
            DispatchQueue.main.async {
                if let invoiceHash = invoice.description.getInvoiceHash(), let paymentDetails = BitcoinManager.shared.getPaymentDetails(paymentHash: invoiceHash) {
                    CacheManager.storeInvoiceTimestamp(preimage: paymentDetails.cacheID, timestamp: Int(Date().timeIntervalSince1970))
                }
            }
            
            await self.withdraw(to: invoice.description, createdAt: Date(), amount: amount, callbackURL: callbackURL, k1: k1)
        }
    }
    
    func withdraw(to invoice:String, createdAt:Date, amount:Int, callbackURL:String, k1:String) async {
        
        let sendVC = self as? SendViewController
        
        let actualUrl = lnurlCallbackURL(callbackURL, adding: ["k1": k1, "pr": invoice])
        Log.debug("Actual URL: \(actualUrl)")
        
        await CallsManager.makeApiCall(url: actualUrl, parameters: nil, getOrPost: .get, reportDecodeFailures: false) { result in
            DispatchQueue.main.async {
                sendVC?.stopLNURLSpinner()
                
                switch result {
                case .success(let actualDataDict):
                    guard let receivedStatus = actualDataDict["status"] as? String, receivedStatus == "OK" else {
                        SentryManager.countMetric("lnurl.withdraw.failure.1")
                        let errorMessage:String = (actualDataDict["reason"] as? String) ?? "Unexpected error"
                        self.showAlert(title: Language.getWord(withID: "withdrawrequest"), message: "\(Language.getWord(withID: "lnurlfail1")) \(errorMessage)", buttons: [.dismiss(Language.getWord(withID: "okay"))])
                        return
                    }
                    // Successful withdrawal.
                    SentryManager.countMetric("lnurl.withdraw.success")
                case .failure(let error):
                    Log.info("Error: \(error.localizedDescription)")
                    SentryManager.countMetric("lnurl.withdraw.failure.3")
                    self.showLNURLRequestFailed(error) {
                        // The invoice expires after an hour, so leave the service time to pay it.
                        guard Date().timeIntervalSince(createdAt) < 50 * 60 else {
                            self.sendWithdrawRequest(callbackURL: callbackURL, amount: amount, k1: k1)
                            return
                        }
                        sendVC?.startLNURLSpinner()
                        Task { await self.withdraw(to: invoice, createdAt: createdAt, amount: amount, callbackURL: callbackURL, k1: k1) }
                    }
                }
            }
        }
    }
    
    func confirmWithdrawRequest() {
        guard let sendVC = self as? SendViewController,
              let callback = sendVC.pendingWithdrawCallback,
              let k1 = sendVC.pendingWithdrawK1,
              let minAmount = sendVC.pendingWithdrawMinAmount else {
            return
        }
        
        // Use the fixed amount (min and max are the same)
        sendWithdrawRequest(callbackURL: callback, amount: minAmount, k1: k1)
        
        // Clear pending data
        sendVC.pendingWithdrawCallback = nil
        sendVC.pendingWithdrawK1 = nil
        sendVC.pendingWithdrawMinAmount = nil
        sendVC.pendingWithdrawMaxAmount = nil
    }
    
    func showLNURLAuthConfirmation(_ request: LNURLAuthRequest) {
        let sendVC = self as? SendViewController
        let websiteVC = self as? WebsiteViewController
        
        let domain = request.callbackURL.host ?? "Unknown website"
        let actionText = request.action.friendlyActionText()
        sendVC?.pendingLnurlAuth = request
        websiteVC?.pendingLnurlAuth = request
        
        self.showAlert(title: Language.getWord(withID: "lnurl"), message: Language.getWord(withID: "lnauth1").replacingOccurrences(of: "<action>", with: actionText.lowercased()).replacingOccurrences(of: "<domain>", with: domain), buttons: [.action(Language.getWord(withID: "cancel")) { self.cancelLnurlAuth() }, .action(actionText) { self.performLnurlAuth() }])
    }
    
    func cancelLnurlAuth() {
        let sendVC = self as? SendViewController
        let websiteVC = self as? WebsiteViewController
        sendVC?.pendingLnurlAuth = nil
        sendVC?.stopLNURLSpinner()
        websiteVC?.pendingLnurlAuth = nil
        websiteVC?.isHandlingLnurlAuth = false
    }

    func cancelLnurlPay() {
        let sendVC = self as? SendViewController
        let websiteVC = self as? WebsiteViewController
        sendVC?.stopLNURLSpinner()
        websiteVC?.isHandlingLnurlAuth = false
    }
    
    func performLnurlAuth() {
        let sendVC = self as? SendViewController
        let websiteVC = self as? WebsiteViewController
        guard let request = (sendVC?.pendingLnurlAuth ?? websiteVC?.pendingLnurlAuth) else { return }
        sendVC?.pendingLnurlAuth = nil
        sendVC?.startLNURLSpinner()
        websiteVC?.pendingLnurlAuth = nil
        
        guard request.callbackURL.scheme == "https" else {
            Log.info("Insecure URL.")
            self.failedLnUrlAuth()
            return
        }
        guard request.k1.count == 32 else {
            Log.info("Invalid K1.")
            self.failedLnUrlAuth()
            return
        }
        guard let domain = request.callbackURL.host?.lowercased() else {
            Log.info("Invalid callback URL.")
            self.failedLnUrlAuth()
            return
        }
        
        // Derive domain-specific auth private key
        guard let walletAuthSeed = getLNURLAuthSeed() else {
            Log.info("Could not get wallet auth seed.")
            self.failedLnUrlAuth()
            return
        }
        let authPrivateKey:P256K.Signing.PrivateKey
        do {
            authPrivateKey = try deriveLNURLAuthKey(forDomain: domain, walletAuthSeed: walletAuthSeed)
        } catch {
            Log.info("Could not get authPrivateKey.")
            self.failedLnUrlAuth()
            return
        }
        
        let publicKeyHex:String
        do {
            publicKeyHex = try compressedPublicKeyHex(from: authPrivateKey.publicKey.dataRepresentation)
        } catch {
            Log.info("Could not get compressed public key.")
            self.failedLnUrlAuth(reason: "Invalid auth public key format.")
            return
        }
        let signatureDERHex:String
        do {
            signatureDERHex = try signLNURLAuthK1DERHex(k1: request.k1, privateKeyData: authPrivateKey.dataRepresentation)
        } catch {
            Log.info("Could not get signatureDERHex.")
            self.failedLnUrlAuth(reason: "Could not encode LNURL-auth signature.")
            return
        }
        
        let callbackURL:URL
        do {
            callbackURL = try buildLNURLAuthCallbackURL(
                baseURL: request.callbackURL,
                k1Hex: request.k1.hexString,
                sigHex: signatureDERHex,
                keyHex: publicKeyHex
                )
        } catch {
            Log.info("Could not get callbackURL.")
            self.failedLnUrlAuth(reason: "Could not build LNURL-auth callback URL.")
            return
        }
        
        Task {
            let (data, urlResponse):(Data, URLResponse)
            do {
                (data, urlResponse) = try await CallsManager.session.data(from: callbackURL)
            } catch {
                Log.info("Could not get data.")
                self.failedLnUrlAuth(reason: "Network request failed.")
                return
            }
            
            guard let httpResponse = urlResponse as? HTTPURLResponse else {
                self.failedLnUrlAuth(reason: "Invalid auth server response.")
                return
            }
            
            guard (200...299).contains(httpResponse.statusCode) else {
                self.failedLnUrlAuth(reason: "Auth server returned HTTP \(httpResponse.statusCode).")
                return
            }
            
            let authResponse:LNURLAuthResponse
            do {
                authResponse = try JSONDecoder().decode(LNURLAuthResponse.self, from: data)
            } catch {
                Log.info("Could not get response.")
                self.failedLnUrlAuth(reason: "Invalid JSON from auth server.")
                return
            }
            
            DispatchQueue.main.asyncAfter(deadline: .now() + 1) {
                sendVC?.stopLNURLSpinner()
                websiteVC?.isHandlingLnurlAuth = false
                if authResponse.status == "OK" {
                    Log.info("Successful signin.")
                    self.showAlert(title: Language.getWord(withID: "lnurl"), message: Language.getWord(withID: "lnauth2"), buttons: [.dismiss(Language.getWord(withID: "okay"))])
                } else {
                    Log.info("LNURL Auth failed: \(authResponse.reason ?? "Unknown reason")")
                    let reason = authResponse.reason ?? Language.getWord(withID: "lnauth3")
                    self.showAlert(title: Language.getWord(withID: "lnurl"), message: reason, buttons: [.dismiss(Language.getWord(withID: "okay"))])
                }
            }
        }
    }
    
    func failedLnUrlAuth(reason: String? = nil) {
        DispatchQueue.main.asyncAfter(deadline: .now() + 1) {
            (self as? SendViewController)?.stopLNURLSpinner()
            (self as? WebsiteViewController)?.isHandlingLnurlAuth = false
            let message = reason ?? Language.getWord(withID: "lnauth3")
            self.showAlert(title: Language.getWord(withID: "lnurl"), message: message, buttons: [.dismiss(Language.getWord(withID: "okay"))])
        }
    }
    
    func deriveLNURLAuthKey(forDomain domain: String, walletAuthSeed: Data) throws -> P256K.Signing.PrivateKey {
        let normalizedDomain = domain.lowercased()
        
        let keyMaterial = HMAC<CryptoKit.SHA256>.authenticationCode(
            for: Data(normalizedDomain.utf8),
            using: SymmetricKey(data: walletAuthSeed)
        )
        
        return try P256K.Signing.PrivateKey(dataRepresentation: Data(keyMaterial))
    }
}

extension UIViewController {
    
    func rejectInsecureLNURL() {
        Log.info("Rejected an LNURL without https.")
        (self as? SendViewController)?.stopLNURLSpinner()
        self.showAlert(title: Language.getWord(withID: "lnurl"), message: Language.getWord(withID: "lnurlinsecure"), buttons: [.dismiss(Language.getWord(withID: "okay"))])
    }
    
    func rejectInvalidLNURLAmounts() {
        Log.info("Rejected an LNURL with an invalid amount range.")
        (self as? SendViewController)?.stopLNURLSpinner()
        self.showAlert(title: Language.getWord(withID: "lnurl"), message: Language.getWord(withID: "lnurlinvalidamounts"), buttons: [.dismiss(Language.getWord(withID: "okay"))])
    }
    
    func showLNURLRequestFailed(_ error:APIError, retry: @escaping () -> Void) {
        if error.isPermanent {
            self.showAlert(title: Language.getWord(withID: "lnurl"), message: Language.getWord(withID: "lnurlfail3"), buttons: [.dismiss(Language.getWord(withID: "okay"))])
        } else {
            self.showAlert(title: Language.getWord(withID: "lnurl"), message: Language.getWord(withID: "lnurlfail3"), buttons: [.dismiss(Language.getWord(withID: "cancel")), .action(Language.getWord(withID: "tryagain"), retry)])
        }
    }
}

extension String {
    
    // LNURL services must use https, except on Tor.
    func isSecureLNURL() -> Bool {
        guard let components = URLComponents(string: self), let scheme = components.scheme?.lowercased(), let host = components.host?.lowercased() else { return false }
        return scheme == "https" || (scheme == "http" && host.hasSuffix(".onion"))
    }
    
    func matchesLNURLPayRequest(amountMsat:Int, metadata:String?) -> Bool {
        guard let invoice = self.bolt11Invoice(),
              let requestedMsat = UInt64(exactly: amountMsat),
              invoice.amountMilliSatoshis() == requestedMsat
        else { return false }
        guard case .hash(let descriptionHash) = invoice.invoiceDescription() else { return true }
        guard let metadata else { return false }
        let metadataHash = SHA256.hash(data: Data(metadata.utf8)).map { String(format: "%02x", $0) }.joined()
        return descriptionHash.lowercased() == metadataHash
    }
}

func sanitizeLNURLString(_ url: String) -> String {
    url
        .replacingOccurrences(of: "\0", with: "")
        .trimmingCharacters(in: .controlCharacters)
}

func signLNURLAuthK1DERHex(k1: Data, privateKeyData: Data) throws -> String {
    guard k1.count == 32, privateKeyData.count == 32 else {
        throw LNURLAuthError.signingFailed
    }
    
    guard let context = secp256k1_context_create(UInt32(SECP256K1_CONTEXT_SIGN)) else {
        throw LNURLAuthError.signingFailed
    }
    defer { secp256k1_context_destroy(context) }
    
    var signature = secp256k1_ecdsa_signature()
    
    let signResult:Int32 = k1.withUnsafeBytes { k1Bytes in
        privateKeyData.withUnsafeBytes { privateKeyBytes in
            secp256k1_ecdsa_sign(
                context,
                &signature,
                k1Bytes.bindMemory(to: UInt8.self).baseAddress!,
                privateKeyBytes.bindMemory(to: UInt8.self).baseAddress!,
                nil,
                nil
            )
        }
    }
    
    guard signResult == 1 else {
        throw LNURLAuthError.signingFailed
    }
    
    var derData = Data(count: 72)
    var derLength = derData.count
    let serializeResult:Int32 = derData.withUnsafeMutableBytes { derBytes in
        secp256k1_ecdsa_signature_serialize_der(
            context,
            derBytes.bindMemory(to: UInt8.self).baseAddress!,
            &derLength,
            &signature
        )
    }
    
    guard serializeResult == 1 else {
        throw LNURLAuthError.signingFailed
    }
    
    derData = derData.prefix(derLength)
    return derData.hexString
}

extension SendViewController {
    
    func startLNURLSpinner() {
        self.showLoading(id: TestID.Loading.handlingLnurl, message: Language.getWord(withID: "handlinglnurl"))
    }
    
    func stopLNURLSpinner() {
        self.hideLoading()
    }
}

struct LNURLAuthRequest {
    let callbackURL: URL
    let k1: Data
    let action: String?
}

struct LNURLAuthResponse: Codable {
    let status: String
    let reason: String?
}

enum LNURLAuthError: LocalizedError {
    case invalidCallbackURL
    case insecureURL
    case invalidK1
    case invalidKey
    case signingFailed
    case invalidResponse
    case serverError(String)

    var errorDescription: String? {
        switch self {
        case .invalidCallbackURL:
            return "The LNURL-auth callback URL is invalid."
        case .insecureURL:
            return "LNURL-auth requires a secure HTTPS callback URL."
        case .invalidK1:
            return "The LNURL-auth challenge is invalid."
        case .invalidKey:
            return "Could not create a valid LNURL-auth key."
        case .signingFailed:
            return "Could not sign the LNURL-auth challenge."
        case .invalidResponse:
            return "The LNURL-auth server returned an invalid response."
        case .serverError(let reason):
            return reason
        }
    }
}

func buildLNURLAuthCallbackURL(
    baseURL: URL,
    k1Hex: String,
    sigHex: String,
    keyHex: String
) throws -> URL {
    var components = URLComponents(url: baseURL, resolvingAgainstBaseURL: false)
    var queryItems = components?.queryItems ?? []
    
    upsertQueryItem(name: "k1", value: k1Hex, in: &queryItems)
    upsertQueryItem(name: "sig", value: sigHex, in: &queryItems)
    upsertQueryItem(name: "key", value: keyHex, in: &queryItems)

    components?.queryItems = queryItems

    guard let url = components?.url else {
        throw LNURLAuthError.invalidCallbackURL
    }

    return url
}

func upsertQueryItem(name: String, value: String, in queryItems: inout [URLQueryItem]) {
    queryItems.removeAll(where: { $0.name == name })
    queryItems.append(URLQueryItem(name: name, value: value))
}

// Adds parameters to an LNURL callback, which may already have a query string of its own.
func lnurlCallbackURL(_ callback: String, adding parameters: KeyValuePairs<String, String>) -> String {
    guard var components = URLComponents(string: callback) else { return callback }
    
    // The callback's own parameters keep their encoding, and the added values are encoded because k1 comes from the service.
    var queryItems = components.percentEncodedQueryItems ?? []
    for (name, value) in parameters {
        guard let encodedValue = value.addingPercentEncoding(withAllowedCharacters: .urlUnreserved) else { return callback }
        upsertQueryItem(name: name, value: encodedValue, in: &queryItems)
    }
    components.percentEncodedQueryItems = queryItems
    
    return components.string ?? callback
}

extension CharacterSet {
    
    // RFC 3986's unreserved characters, which never need encoding anywhere in a URL.
    static let urlUnreserved = CharacterSet(charactersIn: "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~")
}

func compressedPublicKeyHex(from keyData: Data) throws -> String {
    switch keyData.count {
    case 33:
        guard let prefix = keyData.first, prefix == 0x02 || prefix == 0x03 else {
            throw LNURLAuthError.invalidKey
        }
        return keyData.hexString
    case 65:
        guard keyData.first == 0x04 else {
            throw LNURLAuthError.invalidKey
        }
        
        let x = keyData[1...32]
        let yLastByte = keyData[64]
        let compressedPrefix: UInt8 = (yLastByte & 1) == 0 ? 0x02 : 0x03
        
        var compressedData = Data([compressedPrefix])
        compressedData.append(contentsOf: x)
        return compressedData.hexString
    default:
        throw LNURLAuthError.invalidKey
    }
}

func getLNURLAuthSeed() -> Data? {
    guard let mnemonic = CacheManager.getMnemonic() else { return nil }
    
    let normalizedMnemonic = mnemonic
        .trimmingCharacters(in: .whitespacesAndNewlines)
        .lowercased()
    
    let master = SymmetricKey(data: Data(normalizedMnemonic.utf8))
    
    let authSeed = HMAC<CryptoKit.SHA256>.authenticationCode(
        for: Data("bittr-lnurl-auth-seed-v1".utf8), // Don't change this String without using version control.
        using: master
    )
    
    return Data(authSeed)
}

extension String? {
    
    func friendlyActionText() -> String {
        switch self?.lowercased() {
        case "login":
            return "Log in"
        case "register":
            return "Register"
        case "link":
            return "Link account"
        case "auth":
            return "Authenticate"
        default:
            return "Authenticate"
        }
    }
}
