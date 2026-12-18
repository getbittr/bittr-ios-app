//
//  ShowPin.swift
//  bittr
//
//  Created by Tom Melters on 08/02/2024.
//

import UIKit

extension CoreViewController {
    
    @objc func appWillResignActive() {
        guard !self.isReadingNFCTag else { return }
        self.showPrivacyCover()
    }
    
    @objc func appDidBecomeActive() {
        self.isReadingNFCTag = false
        self.hidePrivacyCover()
        
        if self.incomingPaymentIsWaiting, self.userHasSignedIn, self.walletHasSynced {
            self.handleHTLCNotification()
        }
    }
    
    func nfcTagReadingEnded() {
        self.isReadingNFCTag = false
        
        // The app switcher can open over the NFC sheet without the app resigning active again.
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.5) {
            guard !self.isReadingNFCTag, UIApplication.shared.applicationState != .active else { return }
            self.showPrivacyCover()
        }
    }
    
    func showPrivacyCover() {
        guard self.privacyCover == nil, let window = self.view.window else { return }
        
        let cover = UIView(frame: window.bounds)
        cover.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        cover.backgroundColor = Colors.getColor("yelloworblue3")
        
        let logoView = UIView()
        logoView.translatesAutoresizingMaskIntoConstraints = false
        cover.addSubview(logoView)
        
        let isDarkMode = CacheManager.darkModeIsOn()
        let logo = UIImageView(image: UIImage(named: isDarkMode ? "logodarkmode80" : "logo80"))
        logo.contentMode = .scaleAspectFit
        logo.translatesAutoresizingMaskIntoConstraints = false
        logoView.addSubview(logo)
        
        let text = UIImageView(image: UIImage(named: isDarkMode ? "bittrtextwhite" : "bittrtext"))
        text.contentMode = .scaleAspectFit
        text.translatesAutoresizingMaskIntoConstraints = false
        logoView.addSubview(text)
        
        NSLayoutConstraint.activate([
            logoView.widthAnchor.constraint(equalToConstant: 106),
            logoView.heightAnchor.constraint(equalToConstant: 30),
            logoView.centerXAnchor.constraint(equalTo: cover.centerXAnchor),
            logoView.centerYAnchor.constraint(equalTo: cover.centerYAnchor),
            
            // Square, filling the icon slot at the leading edge.
            logo.leadingAnchor.constraint(equalTo: logoView.leadingAnchor),
            logo.centerYAnchor.constraint(equalTo: logoView.centerYAnchor),
            logo.widthAnchor.constraint(equalTo: logoView.heightAnchor),
            logo.heightAnchor.constraint(equalTo: logoView.heightAnchor),
            
            text.trailingAnchor.constraint(equalTo: logoView.trailingAnchor),
            text.centerYAnchor.constraint(equalTo: logoView.centerYAnchor, constant: 0.5),
            text.widthAnchor.constraint(equalTo: logoView.heightAnchor, multiplier: 2.17971),
            text.heightAnchor.constraint(equalTo: logoView.heightAnchor, multiplier: 0.94)
        ])
        
        window.addSubview(cover)
        self.privacyCover = cover
    }
    
    func hidePrivacyCover() {
        self.privacyCover?.removeFromSuperview()
        self.privacyCover = nil
    }
    
    @objc func appDidEnterBackground() {
        // Make sure the cover is up for the app switcher snapshot.
        self.showPrivacyCover()
        
        // Keep track of when the app was backgrounded, on a clock the device time can't move.
        self.backgroundedAt = ContinuousClock.now
        // Interrupt BDK scan if ongoing.
        BitcoinManager.shared.markBdkScanInterrupted()
    }
    
    @objc func appWillEnterForeground() {
        self.retryOnchainScanIfNeeded()
        self.homeVC?.refreshValueCard()
        guard let wentAway = self.backgroundedAt else { return }
        self.backgroundedAt = nil
        
        // If app was backgrounded for more than 120s, user needs to reauthenticate.
        guard ContinuousClock.now - wentAway >= .seconds(120) else { return }
        if self.userHasSignedIn {
            self.lockForReauthentication()
        } else {
            self.clearUnlockAfterTimeAway()
        }
    }
    
    func retryOnchainScanIfNeeded() {
        
        // Retry failed BDK start.
        if BitcoinManager.shared.bdkWallet == nil, BitcoinManager.shared.ldkNode != nil, self.walletHasSynced {
            Log.info("BDK hasn't started yet. Retrying it on foreground.")
            DispatchQueue.global(qos: .userInitiated).async {
                self.startBDK()
            }
            return
        }
        
        // Retry failed BDK scan.
        guard BitcoinManager.shared.bdkWallet != nil, !BitcoinManager.shared.bdkWalletHasBeenScanned else { return }
        Log.info("No BDK full scan has succeeded yet. Retrying it on foreground.")
        
        // A scan cut off by the background is likely hung, so start a fresh one.
        BitcoinManager.shared.abandonInterruptedBdkScan()
        
        BitcoinManager.shared.didSyncBdkWallet { hasBeenSynced in
            guard hasBeenSynced else { return }
            Log.info("Retried BDK full scan succeeded.")
            
            // Restart background syncs.
            if self.walletSync == nil {
                self.walletSync = BackgroundSync()
                self.walletSync!.start()
            }
            
            // Update labels.
            self.homeVC?.sendVC?.setSendAllLabel()
            self.homeVC?.moveVC?.swapVC?.calculateSendableAmount()
        }
    }
    
    func lockForReauthentication() {
        guard self.userHasSignedIn, self.currentPage != .pin else { return }
        guard !self.resettingPin, !self.removingWalletForIncorrectPin, !self.isRemovalInFlight else { return }
        Log.info("App was backgrounded for longer than 120s. Asking for the PIN again.")
        
        self.view.endEditing(true)
        
        // Close any active segues.
        if self.presentedViewController != nil { self.dismiss(animated: false) }
        self.hideSettings()
        
        self.holdLoadingUntilSignIn()
        self.hideAlertOnOwnView()
        
        // Prepare and show PinVC.
        self.pinVC?.clearPinField()
        self.userHasSignedIn = false
        self.lockedDuringSignup = self.currentPage == .signup
        UIView.performWithoutAnimation { self.showPin(keepingSignup: self.lockedDuringSignup) }
    }
    
    func clearUnlockAfterTimeAway() {
        guard !self.removingWalletForIncorrectPin, !self.isRemovalInFlight, !self.genericSpinner.isAnimating else { return }
        
        if self.currentPage == .signup, self.resettingPin || (self.signupViewController()?.currentPage ?? 3) <= 2 {
            // A recovery phrase entered for a PIN reset or a restore doesn't outlast the time away.
            Log.info("App was backgrounded for longer than 120s. Restarting the recovery phrase entry.")
            self.view.endEditing(true)
            self.hideAlertOnOwnView()
            self.hideSignup()
            self.launchSignup(onPage: 2, checkConnection: false)
            self.signupContainerView.alpha = 1
            if self.resettingPin {
                // Bring back a removal or missing PIN alert that was closed.
                self.checkWalletRemoval()
            }
        } else if self.currentPage == .pin {
            // Try again would otherwise still use the PIN typed before.
            self.hideAlertOnOwnView()
            self.pinVC?.clearPinField()
            self.checkWalletRemoval()
        }
    }
    
    func showPin(keepingSignup:Bool = false, completion: (() -> Void)? = nil) {
        guard self.currentPage != .pin else {
            completion?()
            return
        }
        
        if self.currentPage == .signup {
            // Place PinVC above SignupVC.
            NSLayoutConstraint.deactivate([self.pinBottom])
            self.pinBottom = NSLayoutConstraint(item: self.pinContainerView, attribute: .bottom, relatedBy: .equal, toItem: self.view, attribute: .top, multiplier: 1, constant: 0)
            NSLayoutConstraint.activate([self.pinBottom])
            self.view.layoutIfNeeded()
            self.pinContainerView.alpha = 1
            
            // Lower SignupVC out of view, and PinVC into view.
            UIView.animate(withDuration: 0.8, delay: 0, usingSpringWithDamping: 0.75, initialSpringVelocity: 0, options: .curveEaseInOut) {
                NSLayoutConstraint.deactivate([self.signupBottom, self.pinBottom])
                self.pinBottom = NSLayoutConstraint(item: self.pinContainerView, attribute: .bottom, relatedBy: .equal, toItem: self.view, attribute: .bottom, multiplier: 1, constant: 0)
                self.signupBottom = NSLayoutConstraint(item: self.signupContainerView, attribute: .top, relatedBy: .equal, toItem: self.view, attribute: .bottom, multiplier: 1, constant: 0)
                NSLayoutConstraint.activate([self.signupBottom, self.pinBottom])
                self.view.layoutIfNeeded()
            } completion: { finished in
                
                // Reset signup positioning.
                self.signupContainerView.alpha = 0
                NSLayoutConstraint.deactivate([self.signupBottom])
                self.signupBottom = NSLayoutConstraint(item: self.signupContainerView, attribute: .bottom, relatedBy: .equal, toItem: self.view, attribute: .bottom, multiplier: 1, constant: 0)
                NSLayoutConstraint.activate([self.signupBottom])
                self.view.layoutIfNeeded()
                
                self.currentPage = .pin
                if !keepingSignup {
                    self.hideSignup()
                }
                completion?()
            }
        } else {
            // Slide from Home back to Pin.
            self.pinContainerView.alpha = 1
            UIView.animate(withDuration: 0.8, delay: 0, usingSpringWithDamping: 0.75, initialSpringVelocity: 0, options: .curveEaseInOut) {
                NSLayoutConstraint.deactivate([self.signupBottom, self.pinBottom, self.homeContainerTop, self.menuBarBottom])
                self.pinBottom = NSLayoutConstraint(item: self.pinContainerView, attribute: .bottom, relatedBy: .equal, toItem: self.view, attribute: .bottom, multiplier: 1, constant: 0)
                self.signupBottom = NSLayoutConstraint(item: self.signupContainerView, attribute: .bottom, relatedBy: .equal, toItem: self.view, attribute: .bottom, multiplier: 1, constant: 0)
                self.homeContainerTop = NSLayoutConstraint(item: self.homeContainerView, attribute: .top, relatedBy: .equal, toItem: self.view, attribute: .bottom, multiplier: 1, constant: 0)
                self.menuBarBottom = NSLayoutConstraint(item: self.menuBarContainer, attribute: .bottom, relatedBy: .equal, toItem: self.homeContainerView, attribute: .bottom, multiplier: 1, constant: -30)
                NSLayoutConstraint.activate([self.signupBottom, self.pinBottom, self.homeContainerTop, self.menuBarBottom])
                self.view.layoutIfNeeded()
            } completion: { finished in
                self.userHasSignedIn = false
                self.currentPage = .pin
                completion?()
            }
        }
    }
    
    func fromPinToHome() {
        self.hidePinAndSignup {
            self.pinContainerView.alpha = 0
            
            if !self.walletHasSynced, self.lightningNotification != nil || self.incomingPaymentIsWaiting || self.needsToHandleURI() {
                // A notification will be handled after syncing the wallet.
                self.showLoading(id: TestID.Loading.syncingWallet, message: Language.getWord(withID: "syncingwallet3"))
            }
        }
    }
    
    
    func showSignup() {
        // Slide from HomeVC or PinVC to SignupVC.
        
        // Show SignupVC.
        self.signupContainerView.alpha = 1
        
        if self.currentPage == .home {
            // We're navigating from Home to Signup.
            
            UIView.animate(withDuration: 0.8, delay: 0, usingSpringWithDamping: 0.75, initialSpringVelocity: 0, options: .curveEaseInOut) {
                NSLayoutConstraint.deactivate([self.signupBottom, self.pinBottom, self.homeContainerTop, self.menuBarBottom])
                self.pinBottom = NSLayoutConstraint(item: self.pinContainerView, attribute: .bottom, relatedBy: .equal, toItem: self.view, attribute: .bottom, multiplier: 1, constant: 0)
                self.signupBottom = NSLayoutConstraint(item: self.signupContainerView, attribute: .bottom, relatedBy: .equal, toItem: self.view, attribute: .bottom, multiplier: 1, constant: 0)
                self.homeContainerTop = NSLayoutConstraint(item: self.homeContainerView, attribute: .top, relatedBy: .equal, toItem: self.view, attribute: .bottom, multiplier: 1, constant: 0)
                self.menuBarBottom = NSLayoutConstraint(item: self.menuBarContainer, attribute: .bottom, relatedBy: .equal, toItem: self.homeContainerView, attribute: .bottom, multiplier: 1, constant: -30)
                NSLayoutConstraint.activate([self.signupBottom, self.pinBottom, self.homeContainerTop, self.menuBarBottom])
                self.view.layoutIfNeeded()
            }
            self.currentPage = .signup
        } else if self.currentPage == .pin {
            // We're navigating from PIN to Signup.
            
            // Place SignupVC underneath the PinVC.
            NSLayoutConstraint.deactivate([self.signupBottom])
            self.signupBottom = NSLayoutConstraint(item: self.signupContainerView, attribute: .top, relatedBy: .equal, toItem: self.view, attribute: .bottom, multiplier: 1, constant: 0)
            NSLayoutConstraint.activate([self.signupBottom])
            self.view.layoutIfNeeded()
            
            // Raise PinVC out of view, and SignupVC into view.
            UIView.animate(withDuration: 0.8, delay: 0, usingSpringWithDamping: 0.75, initialSpringVelocity: 0, options: .curveEaseInOut) {
                NSLayoutConstraint.deactivate([self.signupBottom, self.pinBottom])
                self.pinBottom = NSLayoutConstraint(item: self.pinContainerView, attribute: .bottom, relatedBy: .equal, toItem: self.view, attribute: .top, multiplier: 1, constant: 0)
                self.signupBottom = NSLayoutConstraint(item: self.signupContainerView, attribute: .bottom, relatedBy: .equal, toItem: self.view, attribute: .bottom, multiplier: 1, constant: 0)
                NSLayoutConstraint.activate([self.signupBottom, self.pinBottom])
                self.view.layoutIfNeeded()
            } completion: { finished in
                
                // Reset pin positioning.
                self.pinContainerView.alpha = 0
                NSLayoutConstraint.deactivate([self.pinBottom])
                self.pinBottom = NSLayoutConstraint(item: self.pinContainerView, attribute: .bottom, relatedBy: .equal, toItem: self.view, attribute: .bottom, multiplier: 1, constant: 0)
                NSLayoutConstraint.activate([self.pinBottom])
                self.view.layoutIfNeeded()
                
                self.bringBackHeldLoading()
            }
            self.currentPage = .signup
        }
    }
    
    func fromSignupToHome() {
        // Move from Signup to Home.
        self.hidePinAndSignup {
            self.hideSignup()
        }
    }
    
    
    func hideSignup() {
        
        // Remove signup view from container.
        self.signupContainerView.alpha = 0
        for eachChild in self.children where eachChild.viewIfLoaded?.superview == self.signupContainerView {
            eachChild.willMove(toParent: nil)
            eachChild.view.removeFromSuperview()
            eachChild.removeFromParent()
        }
        for eachSubview in self.signupContainerView.subviews {
            eachSubview.removeFromSuperview()
        }
    }
    
    func hidePinAndSignup(completion: (() -> Void)? = nil) {
        self.currentPage = .home
        // A running sync hands off the pending work when it finishes.
        let walletHadSynced = self.walletHasSynced
        UIView.animate(withDuration: 0.8, delay: 0, usingSpringWithDamping: 0.75, initialSpringVelocity: 0, options: .curveEaseInOut) {
            NSLayoutConstraint.deactivate([self.signupBottom, self.pinBottom, self.homeContainerTop, self.menuBarBottom])
            self.pinBottom = NSLayoutConstraint(item: self.pinContainerView, attribute: .bottom, relatedBy: .equal, toItem: self.view, attribute: .top, multiplier: 1, constant: 0)
            self.signupBottom = NSLayoutConstraint(item: self.signupContainerView, attribute: .bottom, relatedBy: .equal, toItem: self.view, attribute: .top, multiplier: 1, constant: 0)
            self.homeContainerTop = NSLayoutConstraint(item: self.homeContainerView, attribute: .top, relatedBy: .equal, toItem: self.view, attribute: .top, multiplier: 1, constant: 0)
            self.menuBarBottom = NSLayoutConstraint(item: self.menuBarContainer, attribute: .bottom, relatedBy: .equal, toItem: self.view.safeAreaLayoutGuide, attribute: .bottom, multiplier: 1, constant: 10)
            NSLayoutConstraint.activate([self.signupBottom, self.pinBottom, self.homeContainerTop, self.menuBarBottom])
            self.view.layoutIfNeeded()
        } completion: { finished in
            self.bringBackHeldLoading()
            completion?()
            
            if walletHadSynced, self.userHasSignedIn {
                // Handle what arrived while signup or the PIN was up.
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.5) {
                    self.handlePendingWork()
                }
            }
        }
    }
    
}

enum CurrentPage {
    case home
    case pin
    case signup
}
