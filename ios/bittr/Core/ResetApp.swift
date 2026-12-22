//
//  ResetApp.swift
//  bittr
//
//  Created by Tom Melters on 08/02/2024.
//

import UIKit
import LDKNode

extension CoreViewController {
    
    func startPinReset() {
        
        // Set pin reset attempt.
        self.resettingPin = true
        
        // Launch signup for mnemonic check.
        self.launchSignup(onPage: 2)
        
        // Show signup.
        self.showSignup()
    }
    
    func launchSignup(onPage:Int, checkConnection:Bool = true) {
        
        // A signup kept behind the PIN screen makes way for the new one.
        if self.lockedDuringSignup {
            self.lockedDuringSignup = false
            self.hideSignup()
        }
        
        if self.signupContainerView.subviews.count == 0 {
            // Add signup view to container.
            let storyboard = UIStoryboard(name: "Main", bundle: Bundle.main)
            let newChild = storyboard.instantiateViewController(withIdentifier: "Signup")
            (newChild as! SignupViewController).coreVC = self
            self.addChild(newChild)
            newChild.view.frame.size = self.signupContainerView.frame.size
            self.signupContainerView.addSubview(newChild.view)
            newChild.didMove(toParent: self)
            
            (newChild as! SignupViewController).animateTransition = false
            (newChild as! SignupViewController).moveToPage(onPage, checkConnection: checkConnection)
        }
    }
    
    func restoreWalletTapped(removalConfirmed:Bool = false) {
        // This function is reached from:
        // - The RestoreVC in case the user has lost their mnemonic and pin (before syncing).
        // - The HomeVC finalizeSync function in case the user has lost their mnemonic and pin (after syncing).
        // - The PinVC in case the user has entered the wrong pin 10 times.
        // - The DeviceVC when the user wants to remove their wallet.
        Log.info("Restore wallet tapped.")
        
        if !self.walletHasSynced {
            if self.resettingPin, self.walletIsUnreadable, CacheManager.mnemonicIsUnreadable() {
                Log.info("The user wants to remove an unreadable wallet from the Reset PIN view.")
                let message = LightningStorage.hasLightningState() ? "removeunreadablewallet" : "removewallet1"
                self.showAlert(title: Language.getWord(withID: "removewalletfromdevice"), message: Language.getWord(withID: message), buttons: [.dismiss(Language.getWord(withID: "cancel")), .action(Language.getWord(withID: "removewalletfromdevice")) { self.performWalletReset(walletIsUnreadable: true) }])
            } else if self.resettingPin {
                Log.info("The user wants to remove the wallet from the Reset PIN view.")
                self.showAlert(title: Language.getWord(withID: "removewalletfromdevice"), message: Language.getWord(withID: "removewallet1"), buttons: [.dismiss(Language.getWord(withID: "cancel")), .action(Language.getWord(withID: "removewalletfromdevice")) { self.startWalletInBackground() }])
            } else if self.removingWalletForIncorrectPin {
                Log.info("Will start wallet in background.")
                self.startWalletInBackground()
            } else {
                Log.info("Wallet is syncing.")
                self.showAlert(id: TestID.Alert.syncingWallet, title: Language.getWord(withID: "syncingwallet"), message: Language.getWord(withID: "syncingwallet2"), buttons: [.dismiss(Language.getWord(withID: "okay"))])
            }
        } else {
            Log.info("Wallet is ready.")

            // HARD RULE: never wipe while a channel is open OR while closed-channel
            // funds are still settling on-chain. The wipe deletes the LDK channel
            // state needed to sweep those funds, which a BIP39 seed alone cannot
            // reconstruct — catastrophic for a force-closed channel. We only ever
            // cooperatively close, then wait for the funds to land before resetting.
            if !BitcoinManager.shared.channelsFullyClosedAndSwept() {
                
                if !self.removingWalletForIncorrectPin {
                    self.genericSpinner.stopAnimating()
                    self.fullViewCover.alpha = 0
                }
                
                if BitcoinManager.shared.listChannels().getActiveChannel() != nil {
                    Log.info("Channel still open — initiating cooperative close before any reset.")
                    if self.removingWalletForIncorrectPin {
                        guard !self.isRemovalInFlight else {
                            Log.info("Channel close already in flight — skipping duplicate.")
                            return
                        }
                        self.isRemovalInFlight = true
                        self.closeChannelConfirmed()
                    } else {
                        self.showRemovalAlert(title: Language.getWord(withID: "removewallet"), message: Language.getWord(withID: "restorewallet4"), buttons: [.dismiss(Language.getWord(withID: "cancel")), .action(Language.getWord(withID: "closechannel")) { self.closeChannelAlert() }])
                    }
                } else {
                    // Channel is closed but the funds haven't fully returned
                    // on-chain yet (still being swept). Don't wipe — tell the
                    // user to come back once it has settled.
                    Log.info("Channel closed but funds still settling — deferring wallet reset.")
                    
                    // Release the single-flight guard so the wipe can proceed once swept.
                    self.isRemovalInFlight = false
                    
                    if self.removingWalletForIncorrectPin {
                        // User is locked out. Show "Try again" button, as only available user action.
                        self.showAlert(title: Language.getWord(withID: "removewallet"), message: Language.getWord(withID: "stillclosing"), buttons: [.action(Language.getWord(withID: "tryagain")) { self.startWalletInBackground() }])
                    } else {
                        // Manual removal is deferred until the close settles — remember it
                        // so the next launch can offer to resume (covers a channel closed
                        // out from under us as well as our own coop close).
                        CacheManager.setWalletRemovalInProgress(true)
                        self.showRemovalAlert(title: Language.getWord(withID: "removewallet"), message: Language.getWord(withID: "stillclosing"), buttons: [.dismiss(Language.getWord(withID: "okay"))])
                    }
                }
            } else {
                // Fully closed and swept — the close is done.
                self.isRemovalInFlight = false
                if self.resettingPin || self.removingWalletForIncorrectPin || removalConfirmed {
                    Log.info("No channels and nothing left to sweep — removing wallet.")
                    self.performWalletReset()
                } else {
                    // Remove wallet.
                    self.genericSpinner.stopAnimating()
                    self.fullViewCover.alpha = 0
                    self.showRemovalAlert(title: Language.getWord(withID: "removewallet"), message: Language.getWord(withID: "restorewallet2"), buttons: [.dismiss(Language.getWord(withID: "cancel")), .action(Language.getWord(withID: "remove")) { self.walletRestoreAlert() }])
                }
            }
        }
    }
    
    func startWalletInBackground() {
        
        // The user wishes to remove the wallet from the device, without signing in.
        Log.info("Start wallet in background.")
        
        // Activate spinner.
        self.fullViewCover.alpha = 0.8
        self.genericSpinner.startAnimating()
        
        // Sync wallet.
        self.startWallet()
    }

    func resumeWalletRemoval() {
        Log.info("Resume wallet removal.")
        self.resettingPin = true
        self.startWalletInBackground()
    }

    // The removal stopped short with the wallet intact, so its pushes are handled again.
    func giveUpWalletRemoval() {
        CacheManager.setWalletRemovalInProgress(false)
        self.handleWaitingPushes()
    }
    
    func cancelWalletRemoval() {
        Log.info("Cancel wallet removal.")
        CacheManager.setWalletRemovalInProgress(false)
        if self.pinIsMissing {
            self.showPinMissingAlert()
        }
    }

    // A removal step can finish after a lock, and its next alert must not skip the PIN.
    func showRemovalAlert(title:String, message:String, buttons:[AlertButton]) {
        guard self.userHasSignedIn || self.resettingPin || self.removingWalletForIncorrectPin else {
            Log.info("Removal alert while locked. Deferring until the PIN is entered.")
            let earlier = self.deferredPresentation
            self.deferredPresentation = { [weak self] in
                earlier?()
                self?.showRemovalAlert(title: title, message: message, buttons: buttons)
            }
            return
        }
        self.showAlert(title: title, message: message, buttons: buttons)
    }
    
    func walletRestoreAlert() {
        self.showAlert(title: Language.getWord(withID: "removewallet"), message: Language.getWord(withID: "restorewallet3"), buttons: [.dismiss(Language.getWord(withID: "cancel")), .action(Language.getWord(withID: "remove")) { self.restoreWalletTapped(removalConfirmed: true) }])
    }
    
    func closeChannelAlert() {
        self.showAlert(title: Language.getWord(withID: "closechannel"), message: Language.getWord(withID: "closechannel2"), buttons: [.dismiss(Language.getWord(withID: "cancel")), .action(Language.getWord(withID: "closechannel")) { self.closeChannelConfirmed() }])
    }
    
    func closeChannelConfirmed() {

        self.fullViewCover.alpha = 0.8
        self.genericSpinner.startAnimating()

        // The user has confirmed the close, so the manual removal is now committed.
        // Mark it in progress so it resumes on the next launch if it doesn't finish
        // this session. (The incorrect-PIN lockout has its own resume path.)
        if !self.removingWalletForIncorrectPin {
            CacheManager.setWalletRemovalInProgress(true)
        }

        guard isConnectedToPeer() else {
            Task {
                let didConnectToPeer = await BitcoinManager.shared.connectToLightningPeer()
                DispatchQueue.main.async {
                    if didConnectToPeer {
                        self.closeChannelConfirmed()
                    } else if self.removingWalletForIncorrectPin {
                        // Close attempt failed — release the single-flight guard.
                        self.isRemovalInFlight = false
                        self.genericSpinner.stopAnimating()
                        self.showAlert(title: Language.getWord(withID: "restorewallet"), message: Language.getWord(withID: "closeretrylater"), buttons: [.action(Language.getWord(withID: "tryagain")) { self.startWalletInBackground() }])
                    } else {
                        // Manual reset: let the user explicitly choose force close.
                        self.genericSpinner.stopAnimating()
                        self.fullViewCover.alpha = 0
                        self.showRemovalAlert(title: Language.getWord(withID: "closechannel6"), message: Language.getWord(withID: "closechannel7"), buttons: [.dismiss(Language.getWord(withID: "cancel")) { self.giveUpWalletRemoval() }, .action(Language.getWord(withID: "forceclose")) { self.forceCloseChannel() }])
                    }
                }
            }
            return
        }
        
        DispatchQueue.global(qos: .userInitiated).async {
            guard let closingChannel = BitcoinManager.shared.listChannels().getActiveChannel() else {
                // No channel to close — re-evaluate the wipe gate (wipes only if the
                // funds have fully settled, otherwise shows the "still closing" alert).
                DispatchQueue.main.async {
                    self.restoreWalletTapped()
                }
                return
            }
            
            do {
                Log.info("Will attempt cooperative channel closure.")
                try BitcoinManager.shared.closeChannel(userChannelId: closingChannel.userChannelId, counterPartyNodeId: closingChannel.counterpartyNodeId)
            } catch {
                Log.info("Unsuccessful channel closure.")
                DispatchQueue.main.async {
                    SentryManager.capture(error, context: "ResetApp row 170")
                    if self.removingWalletForIncorrectPin {
                        // Close attempt failed — release the single-flight guard.
                        self.isRemovalInFlight = false
                        self.genericSpinner.stopAnimating()
                        self.showAlert(title: Language.getWord(withID: "restorewallet"), message: Language.getWord(withID: "closeretrylater"), buttons: [.action(Language.getWord(withID: "tryagain")) { self.startWalletInBackground() }])
                    } else {
                        self.genericSpinner.stopAnimating()
                        self.fullViewCover.alpha = 0
                        self.showRemovalAlert(title: Language.getWord(withID: "closechannel6"), message: Language.getWord(withID: "closechannel7"), buttons: [.dismiss(Language.getWord(withID: "cancel")) { self.giveUpWalletRemoval() }, .action(Language.getWord(withID: "forceclose")) { self.forceCloseChannel() }])
                    }
                }
                return
            }

            // Cooperative close broadcast. The funds return on-chain shortly. We do
            // NOT wipe here — restoreWalletTapped re-checks channelsFullyClosedAndSwept
            // on the next trigger and only wipes once the funds have actually landed.
            DispatchQueue.main.async {
                self.didCloseChannel()
                self.genericSpinner.stopAnimating()

                // Release the single-flight guard: the close is broadcast and a
                // terminal alert is about to go up, so the only way forward is a
                // fresh user-initiated attempt. Holding the guard past this point
                // makes that attempt a silent no-op — and nothing else would ever
                // clear it for the rest of the session.
                self.isRemovalInFlight = false

                if self.removingWalletForIncorrectPin {
                    // User is locked out. Show "Try again" button as only available user action.
                    self.showAlert(title: Language.getWord(withID: "restorewallet"), message: Language.getWord(withID: "stillclosing"), buttons: [.action(Language.getWord(withID: "tryagain")) { self.startWalletInBackground() }])
                } else {
                    self.fullViewCover.alpha = 0
                    self.showRemovalAlert(title: Language.getWord(withID: "restorewallet"), message: Language.getWord(withID: "stillclosing"), buttons: [.dismiss(Language.getWord(withID: "okay"))])
                }
            }
        }
    }

    func forceCloseChannel() {

        // Same as closeChannelConfirmed: keep the cover + spinner up during the
        // force-close attempt until a terminal alert appears.
        self.fullViewCover.alpha = 0.8
        self.genericSpinner.startAnimating()

        // Force close is a manual-only path; the removal is committed, so mark it
        // in progress to resume on the next launch if it doesn't finish.
        CacheManager.setWalletRemovalInProgress(true)
        
        DispatchQueue.global(qos: .userInitiated).async {
            guard let closingChannel = BitcoinManager.shared.listChannels().getActiveChannel() else {
                // No channel to close — re-evaluate the wipe gate rather than wiping
                // unconditionally (there may still be pending sweeps to wait on).
                DispatchQueue.main.async {
                    self.restoreWalletTapped()
                }
                return
            }
            
            // Try force close (unilateral closure)
            Log.info("Attempting force close for channel.")
            Log.debug("Channel ID: \(closingChannel.userChannelId)")
            
            do {
                try BitcoinManager.shared.forceCloseChannel(userChannelId: closingChannel.userChannelId, counterPartyNodeId: closingChannel.counterpartyNodeId)
            } catch {
                Log.info("Unsuccessful channel closure.")
                DispatchQueue.main.async {
                    SentryManager.capture(error, context: "ResetApp row 213")
                    if !self.removingWalletForIncorrectPin {
                        self.genericSpinner.stopAnimating()
                        self.fullViewCover.alpha = 0
                        self.showRemovalAlert(title: Language.getWord(withID: "closechannel"), message: Language.getWord(withID: "forceclose3"), buttons: [.dismiss(Language.getWord(withID: "okay")) { self.giveUpWalletRemoval() }])
                    }
                }
                return
            }
            
            // Successful force close. The to_local output is locked behind a CSV
            // delay and only swept once it expires, so we never wipe here — inform
            // the user and let restoreWalletTapped gate the reset on the funds
            // actually landing on-chain (channelsFullyClosedAndSwept).
            DispatchQueue.main.async {
                self.didCloseChannel()
                self.genericSpinner.stopAnimating()
                self.fullViewCover.alpha = 0
                self.showRemovalAlert(title: Language.getWord(withID: "forceclose"), message: Language.getWord(withID: "forceclose4"), buttons: [.dismiss(Language.getWord(withID: "okay"))])
            }
        }
    }
    
    func performWalletReset(walletIsUnreadable:Bool = false) {
        self.walletIsBeingRemoved = true
        self.hideSettings()
        self.fullViewCover.alpha = 0.8
        self.genericSpinner.startAnimating()
        
        // Stop background sync timer.
        self.walletSync?.stop()
        self.walletSync = nil
        
        // Remember, then reset PIN reset state.
        let wasResettingPin = self.resettingPin
        let wasRemovingWalletForIncorrectPin = self.removingWalletForIncorrectPin
        self.resettingPin = false
        self.removingWalletForIncorrectPin = false
        
        // Remove wallet from device and remove corresponding cached data.
        DispatchQueue.global(qos: .userInitiated).async {
            Log.info("Starting wallet reset cleanup")
            
            // No node starts from here, and the running one stops, so no channel can open after the check below.
            let removalClaimed = BitcoinManager.shared.claimWalletRemoval()
            if removalClaimed, BitcoinManager.shared.ldkNode != nil {
                do {
                    try BitcoinManager.shared.stop()
                    Log.info("Lightning node stopped successfully")
                } catch {
                    Log.info("Error stopping the node: \(error.localizedDescription)")
                    SentryManager.capture(error, context: "ResetApp row 269")
                }
            }
            
            var cleanupSucceeded = false
            let removalBlocked = !removalClaimed || (!walletIsUnreadable && !BitcoinManager.shared.channelsFullyClosedAndSwept())
            if !removalBlocked {
                do {
                    if walletIsUnreadable {
                        try LightningStorage.quarantineLightningState()
                    }
                    // Always clean up documents directory
                    try BitcoinManager.shared.deleteDocuments()
                    Log.info("Documents directory cleaned successfully")
                    
                    // Reset node state to clear all references
                    BitcoinManager.shared.resetNodeState()
                    Log.info("Node state reset completed")
                    
                    cleanupSucceeded = true
                } catch {
                    Log.info("Error during cleanup: \(error.localizedDescription)")
                    SentryManager.capture(error, context: "ResetApp row 269")
                    
                    if !walletIsUnreadable {
                        // Even if everything fails, try to clean up documents (and state).
                        do {
                            Log.info("Attempting final fallback document cleanup")
                            try BitcoinManager.shared.deleteDocuments()
                            BitcoinManager.shared.resetNodeState()
                            Log.info("Final fallback document cleanup successful")
                            cleanupSucceeded = true
                        } catch {
                            Log.info("Final fallback document cleanup failed: \(error.localizedDescription)")
                            SentryManager.capture(error, context: "ResetApp row 282")
                        }
                    } else {
                        // The wallet is unreadable.
                        // Deleting the documents now could delete Lightning data the quarantine didn't move, so an unreadable wallet stays as it is.
                    }
                }
            } else {
                Log.info("A node start was in flight, or a channel or channel funds appeared — nothing removed.")
            }
            
            guard cleanupSucceeded else {
                // Teardown failed.
                Log.info("Wallet reset cleanup did not complete — seed left intact to resume on next launch.")
                DispatchQueue.main.async {
                    // Nothing was removed, so put the removal state back rather
                    // than leaving the app half-reset for the rest of the session.
                    self.resettingPin = wasResettingPin
                    self.removingWalletForIncorrectPin = wasRemovingWalletForIncorrectPin
                    self.walletIsBeingRemoved = false
                    if removalClaimed {
                        BitcoinManager.shared.endWalletRemoval()
                    }
                    
                    // A locked-out or Forgot PIN removal carries on once the wallet has synced again, while the spinner runs, but not twice in a row.
                    let removalCarriesOn = removalBlocked && !walletIsUnreadable && (wasResettingPin || wasRemovingWalletForIncorrectPin) && !self.removalCarriedOnAfterBlock
                    self.removalCarriedOnAfterBlock = removalCarriesOn
                    if !removalCarriesOn {
                        self.genericSpinner.stopAnimating()
                        self.fullViewCover.alpha = 0
                        self.showAlert(title: Language.getWord(withID: "removewallet"), message: Language.getWord(withID: "removalfailed"), buttons: [.dismiss(Language.getWord(withID: "okay"))])
                    }
                    
                    if removalBlocked, !walletIsUnreadable {
                        // Bring back the node the reset stopped.
                        self.walletHasSynced = false
                        self.startWallet()
                    }
                }
                return
            }
            
            // Relaunch the create-wallet flow on main.
            DispatchQueue.main.async {
                self.removalCarriedOnAfterBlock = false
                // Node stopped and files removed, so the seed can go now, last, which completes the removal.
                self.forgetWallet()
                BitcoinManager.shared.endWalletRemoval()
                self.userHasSignedIn = false
                self.walletHasSynced = false
                self.loadingMessageAfterSignIn = nil
                self.deferredPresentation = nil
                self.deferredPayoutChoice = nil
                self.resultAlertsInLine.removeAll()
                self.transactionScreensWaiting.removeAll()
                self.lightningNotification = nil
                self.isHandlingPayout = false
                self.incomingPaymentIsWaiting = false
                self.pendingNotificationId = nil
                self.pendingSuggestedSwapAmount = 0
                self.walletIsBeingRemoved = false
                self.walletReadFailures = 0
                self.walletIsUnreadable = false
                
                // Hide signup view and launch create wallet flow.
                Log.info("ResetApp - Launching signup after cleanup")
                // The wallet is gone, so reach create-wallet even when offline.
                if self.currentPage == .signup, let signupVC = self.signupViewController() {
                    // We're already on Signup (the Restore screen).
                    signupVC.animateTransition = true
                    signupVC.moveToPage(3, checkConnection: false) // Page 3 is create wallet
                } else {
                    // Build Signup, and slide it in when coming from Home or Pin.
                    self.launchSignup(onPage: 3, checkConnection: false) // Page 3 is create wallet
                    self.showSignup()
                }
                
                // Hide spinner.
                DispatchQueue.main.asyncAfter(deadline: .now() + 2.0) {
                    self.genericSpinner.stopAnimating()
                    self.fullViewCover.alpha = 0
                }
            }
        }
    }
    
    func didCloseChannel() {
        Log.info("didCloseChannel() - Clearing channel cache and triggering sync")
        
        // Show the channel's funds as pending until the sync below replaces them.
        BitcoinManager.shared.bittrWallet.pendingBalancesFromChannelClosures += BitcoinManager.shared.bittrWallet.satoshisLightning
        BitcoinManager.shared.bittrWallet.satoshisLightning = 0
        BitcoinManager.shared.bittrWallet.lightningChannels = [ChannelDetails]()
        
        // Show changes immediately in HomeVC and MoveVC.
        self.homeVC?.reloadTransactionsTable()
        self.homeVC?.moveVC?.updateLabels()
        self.homeVC?.moveVC?.changeColors()
        
        // Trigger a fresh sync to get updated channel data.
        DispatchQueue.global(qos: .userInitiated).async {
            do {
                Log.info("Syncing wallet to get updated channel count")
                try BitcoinManager.shared.syncWallets()
            } catch {
                Log.info("Error syncing after channel closure: \(error)")
                SentryManager.capture(error, context: "ResetApp row 347")
                return
            }
            
            DispatchQueue.main.async {
                // Reload channels, balances and transactions from the synced node.
                self.homeVC?.loadWalletData()
                self.homeVC?.moveVC?.updateLabels()
                self.homeVC?.moveVC?.changeColors()
                
                Log.info("Wallet data reloaded after channel closure")
            }
        }
    }
    
    // The signup controller currently in the container, if there is one.
    func signupViewController() -> SignupViewController? {
        return self.children.compactMap { $0 as? SignupViewController }.first
    }

}
