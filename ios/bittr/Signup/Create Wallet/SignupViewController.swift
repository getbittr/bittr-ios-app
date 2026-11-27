//
//  SignupViewController.swift
//  bittr
//
//  Created by Tom Melters on 22/05/2023.
//

import UIKit

class SignupViewController: UIViewController {

    // View that contains the container views of all signup views.
    
    // Container views
    @IBOutlet weak var secondRestorePinContainer: UIView!
    @IBOutlet weak var firstRestorePinContainer: UIView!
    @IBOutlet weak var restoreMnemonicContainer: UIView!
    @IBOutlet weak var createWalletContainer: UIView!
    @IBOutlet weak var createWalletCheckContainer: UIView!
    @IBOutlet weak var newMnemonicContainer: UIView!
    @IBOutlet weak var newMnemonicCheckContainer: UIView!
    @IBOutlet weak var firstPinContainer: UIView!
    @IBOutlet weak var secondPinContainer: UIView!
    @IBOutlet weak var walletReadyContainer: UIView!
    @IBOutlet weak var bittrSignupContainer: UIView!
    @IBOutlet weak var bittrEmailVerificationContainer: UIView!
    @IBOutlet weak var bittrDetailsContainer: UIView!
    @IBOutlet weak var bittrFinalContainer: UIView!
    
    // Leading constraint
    @IBOutlet weak var containerViewsLeading: NSLayoutConstraint!
    
    // Variables
    var currentPage = 0
    var coreVC:CoreViewController?
    var allContainerViews = [UIView]()
    var embedViewIdentifiers = ["Restore3", "Restore2", "Restore", "Signup1", "Signup2", "Signup3", "Signup4", "Signup5", "Signup6", "Signup7", "Transfer1", "Transfer15", "Transfer2", "Transfer3"]
    var enteredPin = ""
    var currentIbanID = ""
    var animateTransition = true
    
    override func viewDidLoad() {
        super.viewDidLoad()
        
        self.allContainerViews = [self.secondRestorePinContainer, self.firstRestorePinContainer, self.restoreMnemonicContainer, self.createWalletContainer, self.createWalletCheckContainer, self.newMnemonicContainer, self.newMnemonicCheckContainer, self.firstPinContainer, self.secondPinContainer, self.walletReadyContainer, self.bittrSignupContainer, self.bittrEmailVerificationContainer, self.bittrDetailsContainer, self.bittrFinalContainer]

        NotificationCenter.default.addObserver(self, selector: #selector(screenshotTaken), name: UIApplication.userDidTakeScreenshotNotification, object: nil)
        NotificationCenter.default.addObserver(self, selector: #selector(changeColors), name: NSNotification.Name(rawValue: "changecolors"), object: nil)
    }
    
    override func viewWillAppear(_ animated: Bool) {
        self.changeColors()
    }
    
    func moveToPage(_ thisPage:Int, checkConnection:Bool = true) {
        
        // SECURITY: Prevent access to sensitive pages during PIN reset
        if self.coreVC?.resettingPin == true {
            // During PIN reset, only allow access to restore-related pages (0, 1, 2)
            // Block access to mnemonic display pages (3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13)
            if thisPage > 2 {
                Log.info("SECURITY: Blocked access to page \(thisPage) during PIN reset")
                self.showAlert(
                    title: "Access Restricted",
                    message: "This option is not available during PIN reset for security reasons.",
                    buttons: [.dismiss("OK")])
                return
            }
        }
        
        // Check internet connection, unless the caller must land on this page regardless.
        guard !checkConnection || (self.coreVC ?? self).checkInternetConnection() else { return }
        
        // Identify new view controller.
        let storyboard = UIStoryboard(name: "Main", bundle: Bundle.main)
        let newChild = storyboard.instantiateViewController(withIdentifier: self.embedViewIdentifiers[thisPage])
        
        // Set SignupVC and CoreVC for embedding view controller.
        (newChild as? Restore3ViewController)?.signupVC = self
        (newChild as? Restore3ViewController)?.coreVC = self.coreVC
        
        (newChild as? Restore2ViewController)?.signupVC = self
        (newChild as? Restore2ViewController)?.coreVC = self.coreVC
        
        (newChild as? RestoreViewController)?.signupVC = self
        (newChild as? RestoreViewController)?.coreVC = self.coreVC
        
        (newChild as? Signup1ViewController)?.signupVC = self
        (newChild as? Signup1ViewController)?.coreVC = self.coreVC
        
        (newChild as? Signup2ViewController)?.signupVC = self
        (newChild as? Signup2ViewController)?.coreVC = self.coreVC
        
        (newChild as? Signup3ViewController)?.signupVC = self
        (newChild as? Signup3ViewController)?.coreVC = self.coreVC
        
        (newChild as? Signup4ViewController)?.signupVC = self
        (newChild as? Signup4ViewController)?.coreVC = self.coreVC
        
        (newChild as? Signup5ViewController)?.signupVC = self
        (newChild as? Signup5ViewController)?.coreVC = self.coreVC
        
        (newChild as? Signup6ViewController)?.signupVC = self
        (newChild as? Signup6ViewController)?.coreVC = self.coreVC
        
        (newChild as? Signup7ViewController)?.signupVC = self
        (newChild as? Signup7ViewController)?.coreVC = self.coreVC
        
        (newChild as? Transfer1ViewController)?.signupVC = self
        (newChild as? Transfer1ViewController)?.coreVC = self.coreVC
        
        (newChild as? Transfer2ViewController)?.signupVC = self
        (newChild as? Transfer2ViewController)?.coreVC = self.coreVC
        
        (newChild as? Transfer3ViewController)?.signupVC = self
        (newChild as? Transfer3ViewController)?.coreVC = self.coreVC
        
        (newChild as? Transfer4ViewController)?.signupVC = self
        (newChild as? Transfer4ViewController)?.coreVC = self.coreVC
        
        // A page entered again replaces its earlier copy.
        for eachChild in self.children where eachChild.viewIfLoaded?.superview == self.allContainerViews[thisPage] {
            eachChild.willMove(toParent: nil)
            eachChild.view.removeFromSuperview()
            eachChild.removeFromParent()
        }
        
        // Add new view controller to correct container view.
        self.addChild(newChild)
        newChild.view.frame.size = self.allContainerViews[thisPage].frame.size
        self.allContainerViews[thisPage].addSubview(newChild.view)
        newChild.didMove(toParent: self)
        
        // Update current page
        self.currentPage = thisPage
        
        // SECURITY: Hide sensitive containers during PIN reset
        if self.coreVC?.resettingPin == true {
            // Hide create wallet containers during PIN reset
            self.createWalletContainer.alpha = 0
            self.createWalletCheckContainer.alpha = 0
        } else {
            // Show create wallet containers during normal flow
            self.createWalletContainer.alpha = 1
            self.createWalletCheckContainer.alpha = 1
        }
        
        // Animate slide to next page
        var duration = 0.7
        if !self.animateTransition {
            duration = 0
        }
        
        self.view.layoutIfNeeded()
        UIView.animate(withDuration: duration, delay: 0, usingSpringWithDamping: 0.65, initialSpringVelocity: 0, options: .curveEaseInOut) {
            self.containerViewsLeading.constant = UIScreen.main.bounds.width * CGFloat(-thisPage)
            self.view.layoutIfNeeded()
        } completion: { _ in
            
            // Remove previous pages.
            let currentContainer = self.allContainerViews[self.currentPage]
            for eachChild in self.children where eachChild.viewIfLoaded?.superview != currentContainer {
                eachChild.willMove(toParent: nil)
                eachChild.view.removeFromSuperview()
                eachChild.removeFromParent()
            }
            self.animateTransition = true
        }
        
    }
    
    // The new wallet's mnemonic words, or nil after telling the user why they can't be shown.
    func newMnemonicWords(retry: @escaping () -> Void) -> [String]? {
        do {
            if let words = try CacheManager.readMnemonic()?.components(separatedBy: " "), words.count == 12 {
                return words
            }
            // Without a mnemonic, wallet creation has to start over.
            self.showAlert(title: Language.getWord(withID: "error"), message: Language.getWord(withID: "mnemonicsavefail"), buttons: [.action(Language.getWord(withID: "okay")) { self.moveToPage(3, checkConnection: false) }])
        } catch {
            self.coreVC?.showKeychainUnavailableAlert(retry: retry)
        }
        return nil
    }
    
    @objc func screenshotTaken() {
        // User shouldn't screenshot their mnemonic.
        if self.currentPage == 5 {
            self.showAlert(id: TestID.Alert.noScreenshot, title: Language.getWord(withID: "becareful"), message: Language.getWord(withID: "noscreenshot"), buttons: [.dismiss(Language.getWord(withID: "okay"))])
        }
    }
    
    @objc func changeColors() {
        self.view.backgroundColor = Colors.getColor("yelloworblue3")
    }
    
}
