//
//  CoreViewController.swift
//  bittr
//
//  Created by Tom Melters on 23/03/2023.
//

import UIKit
import LDKNode

class CoreViewController: UIViewController {
    
    // App start booleans
    private var isAwaitingProtectedData = false
    private var walletIsOnDevice = false
    var launchAnimationHasPlayed = false
    private var didCheckWalletRemoval = false
    var userHasSignedIn = false
    var walletHasSynced = false
    
    // Backgrounded app
    var backgroundedAt:ContinuousClock.Instant?
    var deferredPresentation:(() -> Void)? // A screen someone asked for while the PIN was up.
    var deferredPayoutChoice:(() -> Void)? // A channel-full choice made while the PIN was up.
    var resultAlertsInLine = [() -> Void]() // Payment results waiting for the one on screen to be closed.
    weak var resultAlertHost:UIViewController?
    var loadingMessageAfterSignIn:String? // A loading card someone asked for while the PIN was up.
    var privacyCover:UIView? // Hides the wallet from the app switcher snapshot.
    var lockedDuringSignup = false
    
    // Pin reset
    var resettingPin = false
    var removingWalletForIncorrectPin = false
    var isRemovalInFlight = false
    var removalCarriedOnAfterBlock = false
    var walletIsBeingRemoved = false
    var isContinuingStartWallet = false
    
    // Client details (bittrWallet now lives on BitcoinManager.shared)
    var walletSync:BackgroundSync?
    
    // Pending notifications
    var lightningNotification:BittrNotification? {
        didSet {
            // A push leaving its slot has been acted on.
            if let pushId = oldValue?.id, pushId != self.lightningNotification?.id {
                CacheManager.didHandlePush(pushId)
            }
            if self.lightningNotification == nil {
                DispatchQueue.main.async { self.handleWaitingPushes() }
            }
        }
    }
    var isHandlingIncomingHTLC = false
    var incomingPaymentIsWaiting = false
    var isHandlingPayout = false
    var receivedBittrTransaction:Transaction?
    var transactionScreensWaiting = [() -> Void]()
    var pendingNotificationId:String?
    var pendingSuggestedSwapAmount:Int = 0
    var pendingPayout:BittrPendingPayout?
    
    // Pending variables
    var isFromLightningPayment = false
    var pendingLightningInvoice = ""
    
    // Other VCs
    var homeVC:HomeViewController?
    var pinVC:PinViewController?
    var settingsVC:SettingsViewController?
    var signupVC:SignupViewController?
    var buyVC:BuyViewController?
    var swapVC:SwapViewController?
    var receiveVC:ReceiveViewController?
    
    // Articles and Academy
    var allArticles:[String:Article]?
    var tappedArticle:String?
    var downloadedAcademy:[Level]?
    
    // Top bar
    @IBOutlet weak var topBarHeight: NSLayoutConstraint!
    @IBOutlet weak var topBarTop: NSLayoutConstraint!
    @IBOutlet weak var logoTop: NSLayoutConstraint!
    @IBOutlet weak var topBar: UIView!
    @IBOutlet weak var lowerTopBar: UIView!
    @IBOutlet weak var upperYellowCurve: BottomCurveView!
    @IBOutlet weak var lowerYellowCurve: BottomCurveView!
    
    // Logo animation
    @IBOutlet weak var coreVCBackground: UIView!
    @IBOutlet weak var animationCover: UIView!
    @IBOutlet weak var logoView: UIView!
    @IBOutlet weak var logoTextDarkMode: UIImageView!
    @IBOutlet weak var logoIconDarkMode: UIImageView!
    @IBOutlet weak var coverView: UIView!
    @IBOutlet weak var coin1: UIImageView!
    @IBOutlet weak var coin3: UIImageView!
    @IBOutlet weak var firstCoin: UIView!
    @IBOutlet weak var secondCoin: UIView!
    @IBOutlet weak var firstCoinCenterY: NSLayoutConstraint!
    @IBOutlet weak var firstCoinCenterX: NSLayoutConstraint!
    @IBOutlet weak var blackCoin: UIImageView!
    @IBOutlet weak var logoViewWidth: NSLayoutConstraint!
    @IBOutlet weak var finalLogo: UIImageView!
    var logoHasMovedUp = false
    var pinIsMissing = false
    var walletReadFailures = 0 // The number of times the Keychain could not be read.
    var walletIsUnreadable = false
    var currentPage:CurrentPage = .signup
    
    // Year view
    @IBOutlet weak var yearView: UIView!
    @IBOutlet weak var yearLabel: UILabel!
    
    // Container view and constraints for HomeVC
    @IBOutlet weak var homeContainerView: UIView!
    @IBOutlet weak var homeContainerViewLeading: NSLayoutConstraint!
    @IBOutlet weak var homeContainerViewTrailing: NSLayoutConstraint!
    @IBOutlet weak var homeContainerTop: NSLayoutConstraint!
    @IBOutlet weak var infoContainerView: UIView!
    
    // Menu bar elements
    @IBOutlet weak var menuBarContainer: UIView!
    @IBOutlet weak var menuBarBottom: NSLayoutConstraint!
    @IBOutlet weak var selectedView: UIView!
    @IBOutlet weak var selectedViewLeading: NSLayoutConstraint!
    @IBOutlet weak var selectedViewTrailing: NSLayoutConstraint!
    @IBOutlet weak var leftButton: UIButton!
    @IBOutlet weak var middleButton: UIButton!
    @IBOutlet weak var rightButton: UIButton!
    @IBOutlet weak var leftImageUnselected: UIImageView!
    @IBOutlet weak var middleImageUnselected: UIImageView!
    @IBOutlet weak var rightImageUnselected: UIImageView!
    @IBOutlet weak var settingsView: UIView!
    @IBOutlet weak var academyView: UIView!
    @IBOutlet weak var walletView: UIView!
    @IBOutlet weak var walletLabel: UILabel!
    @IBOutlet weak var academyLabel: UILabel!
    var selectedMenuTag = 0
    
    // Container views for PinVC and SignupVC
    @IBOutlet weak var pinContainerView: UIView!
    @IBOutlet weak var signupContainerView: UIView!
    @IBOutlet weak var signupBottom: NSLayoutConstraint!
    @IBOutlet weak var pinBottom: NSLayoutConstraint!
    
    // Syncing status
    @IBOutlet weak var statusConversion: UILabel!
    @IBOutlet weak var statusLightning: UILabel!
    @IBOutlet weak var statusSync: UILabel!
    @IBOutlet weak var statusFinal: UILabel!
    @IBOutlet weak var syncStack: UIView!
    @IBOutlet weak var syncViewBottom: NSLayoutConstraint!
    @IBOutlet weak var syncCloseButton: UIButton!
    
    // Syncing status view
    @IBOutlet weak var statusView: UIView!
    @IBOutlet weak var spinnerConversion: UIActivityIndicatorView!
    @IBOutlet weak var spinnerLDK: UIActivityIndicatorView!
    @IBOutlet weak var spinnerSync: UIActivityIndicatorView!
    @IBOutlet weak var spinnerFinal: UIActivityIndicatorView!
    @IBOutlet weak var checkmarkConversion: UIImageView!
    @IBOutlet weak var checkmarkLDK: UIImageView!
    @IBOutlet weak var checkmarkSync: UIImageView!
    @IBOutlet weak var problemConversion: UIImageView!
    @IBOutlet weak var problemLDK: UIImageView!
    @IBOutlet weak var problemSync: UIImageView!
    @IBOutlet weak var checkmarkFinal: UIImageView!
    
    // Generic spinner
    @IBOutlet weak var fullViewCover: UIView!
    @IBOutlet weak var genericSpinner: UIActivityIndicatorView!
    
    // Settings container
    @IBOutlet weak var settingsBackground: UIView!
    @IBOutlet weak var settingsBackgroundButton: UIButton!
    @IBOutlet weak var settingsContainer: UIView!
    @IBOutlet weak var settingsContainerTop: NSLayoutConstraint!
    var settingsOpenConstant: CGFloat = 0

    override func viewDidLoad() {
        super.viewDidLoad()
        
        // Count app opening.
        SentryManager.countMetric("app.launch.open")
        
        // Load Bittr wallet details.
        BitcoinManager.shared.bittrWallet = CacheManager.parseDevice()
        
        // Identify current dark mode.
        CacheManager.setCurrentDarkMode(darkModeIsOn: self.darkModeIsOn())
        
        // Set words.
        self.setWords()
        self.setBasicStyling()

        // Check wallet.
        self.checkWalletAvailability()
        
        // Watch for the app being backgrounded.
        NotificationCenter.default.addObserver(self, selector: #selector(self.appDidEnterBackground), name: UIApplication.didEnterBackgroundNotification, object: nil)
        NotificationCenter.default.addObserver(self, selector: #selector(self.appWillEnterForeground), name: UIApplication.willEnterForegroundNotification, object: nil)
        NotificationCenter.default.addObserver(self, selector: #selector(self.appWillResignActive), name: UIApplication.willResignActiveNotification, object: nil)
        NotificationCenter.default.addObserver(self, selector: #selector(self.appDidBecomeActive), name: UIApplication.didBecomeActiveNotification, object: nil)
    }
    
    @objc func checkWalletAvailability() {
        // Decide which screen the launch ends on based on whether a wallet exists.
        
        // Reset missing PIN state.
        self.pinIsMissing = false
        
        // Read mnemonic and PIN in Keychain.
        var presence = CacheManager.walletSecretsPresence()
        
        // Check user lockout due to incorrect PIN.
        if presence == .pinMissing, CacheManager.getFailedPinAttempts() >= 10 {
            // The user is being locked out, and the wallet will be removed.
            presence = .present
        }
        
        // Check mnemonic readability in Keychain.
        if presence != .unavailable {
            // The mnemonic has been read successfully. Reset failure count.
            self.walletReadFailures = 0
            self.walletIsUnreadable = false
        }
        
        // Decide what page to show.
        switch presence {
        case .present:
            Log.info("Wallet is available.")
            self.finishAwaitingProtectedDataIfNeeded()
            self.signupContainerView.alpha = 0
            self.pinContainerView.alpha = 1
            self.currentPage = .pin
            
        case .pinMissing:
            Log.info("Wallet is available, but its PIN is missing.")
            self.finishAwaitingProtectedDataIfNeeded()
            self.signupContainerView.alpha = 1
            self.pinContainerView.alpha = 0
            // Setting a new PIN requires the wallet's recovery phrase.
            self.resettingPin = true
            // Explained by checkWalletRemoval, so it doesn't compete with a removal alert.
            self.pinIsMissing = true
            self.launchSignup(onPage: 2, checkConnection: false)
            self.currentPage = .signup
            
        case .absent:
            Log.info("No wallet on this device.")
            self.finishAwaitingProtectedDataIfNeeded()
            self.signupContainerView.alpha = 1
            self.pinContainerView.alpha = 0
            // Clear any stale cached client data and show the create-wallet flow.
            self.forgetWallet()
            self.launchSignup(onPage: 3)
            self.currentPage = .signup
            
        case .unavailable:
            Log.info("The Keychain could not be read.")
            self.presentKeychainUnavailable()
        }
        
        self.walletIsOnDevice = presence == .present || presence == .pinMissing
        self.checkWalletRemovalIfReady()
    }
    
    private func presentKeychainUnavailable() {
        Log.info("Wallet secrets unavailable — showing the retry prompt.")
        self.signupContainerView.alpha = 0
        self.pinContainerView.alpha = 1
        self.fullViewCover.alpha = 0.8
        self.genericSpinner.startAnimating()
        self.currentPage = .pin
        
        if !self.isAwaitingProtectedData {
            self.isAwaitingProtectedData = true
            NotificationCenter.default.addObserver(self, selector: #selector(self.checkWalletAvailability), name: UIApplication.protectedDataDidBecomeAvailableNotification, object: nil)
        }
        
        self.showKeychainUnavailableAlert { self.checkWalletAvailability() }
    }
    
    private func finishAwaitingProtectedDataIfNeeded() {
        guard self.isAwaitingProtectedData else { return }
        self.isAwaitingProtectedData = false
        NotificationCenter.default.removeObserver(self, name: UIApplication.protectedDataDidBecomeAvailableNotification, object: nil)
        self.fullViewCover.alpha = 0
        self.genericSpinner.stopAnimating()
        self.hideAlert()
    }
    
    // Runs checkWalletRemoval once per launch, as soon as a wallet is known to be on the device and the launch animation has played.
    func checkWalletRemovalIfReady() {
        guard self.walletIsOnDevice, self.launchAnimationHasPlayed, !self.didCheckWalletRemoval else { return }
        self.didCheckWalletRemoval = true
        self.checkWalletRemoval()
    }
    
    func checkWalletRemoval() {
        // Upon app launch, check whether the user is locked out.
        // Or whether the user has previously tried removing the wallet.
        if CacheManager.getFailedPinAttempts() >= 10, !self.removingWalletForIncorrectPin {
            Log.info("Wallet is locked out after 10 failed PIN attempts — resuming removal on launch.")
            self.removingWalletForIncorrectPin = true
            self.fullViewCover.alpha = 0.8
            self.genericSpinner.startAnimating()
            self.showAlert(title: Language.getWord(withID: "restorewallet"), message: Language.getWord(withID: "pinlock"), buttons: [.dismiss(Language.getWord(withID: "okay"))])
            
            // Start wallet in background.
            self.startWallet()
        } else if CacheManager.walletRemovalIsInProgress() {
            Log.info("A wallet removal was left in progress — offering to resume it on launch.")
            self.showAlert(title: Language.getWord(withID: "removewalletfromdevice"), message: Language.getWord(withID: "removalinprogress"), buttons: [.action(Language.getWord(withID: "cancel")) { self.cancelWalletRemoval() }, .action(Language.getWord(withID: "removewalletfromdevice")) { self.resumeWalletRemoval() }])
        } else if self.pinIsMissing {
            self.showPinMissingAlert()
        }
    }
    
    // Deletes the wallet's stored details and secrets, and the in-memory details read from them.
    // Main thread only, since the UI reads the in-memory details.
    func forgetWallet() {
        CacheManager.deleteClientInfo()
        BitcoinManager.shared.bittrWallet = CacheManager.parseDevice()
    }
    
    func showPinMissingAlert(then followUp: (() -> Void)? = nil) {
        let okay = Language.getWord(withID: "okay")
        let button = followUp.map { AlertButton.action(okay, $0) } ?? AlertButton.dismiss(okay)
        self.showAlert(title: Language.getWord(withID: "pinmissing"), message: Language.getWord(withID: "pinmissing2"), buttons: [button])
    }
    
    func showKeychainUnavailableAlert(retry: @escaping () -> Void) {
        
        // Check Keychain general availability.
        if UIApplication.shared.isProtectedDataAvailable {
            // The Keychain is available, but the mnemonic cannot be read. Increase failure count.
            self.walletReadFailures += 1
        } else {
            // The device is locked, which explains why the mnemonic cannot be read.
        }
        
        // Allow the user to retry reading the Keychain.
        let tryAgain = AlertButton.action(Language.getWord(withID: "tryagain"), retry)
        
        // Decide whether or not to give the user the option to restore their wallet.
        guard self.walletReadFailures >= 3, self.currentPage == .pin, !self.userHasSignedIn, BitcoinManager.shared.ldkNode == nil else {
            // The mnemonic read has not yet failed 3 times. Do not prompt wallet restore.
            self.showAlert(title: Language.getWord(withID: "keychainunavailabletitle"), message: Language.getWord(withID: "keychainunavailable"), buttons: [tryAgain])
            return
        }
        
        // The mnemonic has been unreadable for 3 consecutive attempts.
        // Give the user the option to restore their wallet with their seed phrase.
        self.showAlert(title: Language.getWord(withID: "keychainunavailabletitle"), message: Language.getWord(withID: "keychainunreadable"), buttons: [.action(Language.getWord(withID: "restorewallet")) { self.restoreUnreadableWallet() }, tryAgain])
    }
    
    func restoreUnreadableWallet() {
        Log.info("The mnemonic in the Keychain is unreadable. The user has opted to restore their wallet.")
        
        // Stop waiting for the Keychain, and remove its cover and alert.
        self.finishAwaitingProtectedDataIfNeeded()
        
        // The user can restore their wallet through the PIN reset flow.
        self.walletIsUnreadable = true
        self.startPinReset()
    }
    
    override func viewWillDisappear(_ animated: Bool) {
        if self.walletSync != nil {
            self.walletSync!.stop()
            self.walletSync = nil
        }
    }
    
    @IBAction func closeSyncTapped(_ sender: UIButton) {
        self.hideSyncView()
    }
    
    @IBAction func settingsTapped(_ sender: UIButton) {
        self.view.endEditing(true)
        self.showSettings()
    }
    
    @IBAction func settingsBackgroundTapped(_ sender: UIButton) {
        self.view.endEditing(true)
        self.hideSettings()
    }
    
}
