//
//  HandleLightningAddressNotification.swift
//  bittr
//
//  Created by Tom Melters on 9/9/25.
//

import UIKit
import LDKNode

extension CoreViewController {
    
    func handleLightningAddressNotification(_ notification: BittrNotification) {
        
        Log.info("Did call handleLightningAddressNotification.")
        
        // Extract the notification data
        guard notification.amountMsat != nil,
              notification.metadata != nil,
              notification.timeSent != nil,
              notification.username != nil,
              notification.endpoint != nil else {
            Log.info("Missing required data in lightning address notification")
            self.hideLoading()
            self.lightningNotification = nil
            return
        }
        
        // Prevent double handling of a single request.
        guard self.paymentRequestBeingAnswered != notification.key else { return }
        
        // Store LNURL notification for handling.
        let wasAlreadyWaiting = self.lightningNotification?.key == notification.key
        self.lightningNotification = notification
        
        // Check if user is signed in
        if !self.userHasSignedIn {
            Log.info("User hasn't signed in yet, store notification for later.")
            self.showAlert(id: TestID.Alert.paymentRequest, title: Language.getWord(withID: "paymentrequest"), message: Language.getWord(withID: "paymentrequest2").replacingOccurrences(of: "<amount>", with: String(notification.amountMsat!/1000).addSpaces()), buttons: [.dismiss(Language.getWord(withID: "okay"))])
        } else if BitcoinManager.shared.status()?.isRunning != true {
            Log.info("Node hasn't started yet.")
            self.showLoading(id: TestID.Loading.syncingWallet, message: Language.getWord(withID: "syncingwallet3"))
        } else {
            // App is unlocked and the node is running.
            let wasAnnounced = wasAlreadyWaiting || notification.wasNotified
            if wasAnnounced { self.hideLoading() }
            
            // A request that no alert, banner or syncing card announced is answered without a card.
            Log.info("Will handle LNURL notification now.")
            self.handleLightningAddressNotificationImmediately(quietly: !wasAnnounced)
        }
    }
    
    func handleLightningAddressNotificationImmediately(quietly: Bool = false) {
        
        guard
            let notification = self.lightningNotification,
            let amountMsats = notification.amountMsat,
            let metadata = notification.metadata,
            let timeSent = notification.timeSent,
            let username = notification.username,
            let endpoint = notification.endpoint
        else {
            Log.info("Missing required data in lightning address notification")
            if !quietly { self.hideLoading() }
            self.lightningNotification = nil
            SentryManager.capture("Required data unavailable while trying to handle LNURL payout.", context: "HandlePaymentNotification row 108")
            self.showAlert(id: TestID.Alert.paymentRequestFailed, title: Language.getWord(withID: "paymentrequest"), message: Language.getWord(withID: "paymentrequestfailed2"), buttons: [.dismiss(Language.getWord(withID: "close"))])
            return
        }
        
        self.paymentRequestBeingAnswered = notification.key
        
        // Show loading UI
        if !quietly { self.showLoading(message: Language.getWord(withID: "generatinginvoice")) }
        
        // Calculate SHA256 hash from metadata
        let descriptionHash = metadata.sha256()
        
        Task {
            let invoice:Bolt11Invoice
            do {
                invoice = try await BitcoinManager.shared.receivePaymentWithHash(
                    amountMsat: UInt64(amountMsats),
                    descriptionHash: descriptionHash,
                    expirySecs: 3600
                )
                Log.info("Generated invoice for lightning address payment.")
            } catch {
                Log.info("Failed to generate invoice for lightning address payment: \(error)")
                DispatchQueue.main.async {
                    // Hide loading UI
                    if !quietly { self.hideLoading() }
                    self.paymentRequestBeingAnswered = nil
                    self.lightningNotification = nil
                    
                    // Capture Sentry error.
                    SentryManager.capture(error, context: "HandleLightningAddressNotification row 98")
                    
                    // Show error message with support contact
                    self.showAlert(id: TestID.Alert.paymentRequestFailed, title: Language.getWord(withID: "paymentrequestfailed"), message: Language.getWord(withID: "paymentrequestfailed2"), buttons: [.dismiss(Language.getWord(withID: "okay"))])
                }
                return
            }
            Log.debug("Invoice: \(invoice.description)")
            
            // Post the invoice to the specified endpoint
            let parameters: [String: Any] = [
                "invoice": invoice.description,
                "amount_msats": amountMsats,
                "description_hash": descriptionHash,
                "time_sent": timeSent,
                "username": username
            ]
            
            self.paymentRequestBeingAnswered = nil
            self.lightningNotification = nil
            await CallsManager.makeApiCall(url: endpoint, parameters: parameters, getOrPost: .post) { result in
                
                DispatchQueue.main.async {
                    if !quietly { self.hideLoading() }
                    
                    switch result {
                    case .success(let receivedDictionary):
                        Log.info("Successfully posted invoice to endpoint.")
                        Log.debug("Dictionary: \(receivedDictionary)")
                        // No alert needed - user will receive payment notification soon.
                    case .failure(let error):
                        Log.info("Failed to post invoice to endpoint: \(error)")
                        // Show error message with support contact
                        self.showAlert(id: TestID.Alert.paymentRequestFailed, title: Language.getWord(withID: "paymentrequestfailed"), message: Language.getWord(withID: "paymentrequestfailed2"), buttons: [.dismiss(Language.getWord(withID: "okay"))])
                    }
                }
            }
        }
    }
    
}
