//
//  Restore3ViewController.swift
//  bittr
//
//  Created by Tom Melters on 29/08/2023.
//

import UIKit
//import KeychainSwift

class Restore3ViewController: UIViewController, UITextFieldDelegate {

    // Confirm new pin for restored wallet.
    
    var previousPIN:String?
    var coreVC:CoreViewController?
    weak var signupVC:SignupViewController?
    private var pinIsStored = false
    
    override func viewDidLoad() {
        super.viewDidLoad()
        
        self.setPreviousPin()
    }
    
    func setPreviousPin() {
        
        if self.signupVC != nil {
            self.previousPIN = self.signupVC!.enteredPin
        }
    }
    
    
    func backButtonTapped() {
        self.signupVC?.moveToPage(1)
    }
    
    func nextButtonTapped(enteredPin:String) {
        
        guard !self.pinIsStored else { return }
        
        guard let previousPIN, enteredPin == previousPIN else {
            self.showAlert(id: TestID.Alert.incorrectPin, title: Language.getWord(withID: "incorrectpin"), message: Language.getWord(withID: "repeatnumber"), buttons: [.dismiss(Language.getWord(withID: "okay"))])
            return
        }
        
        let isResettingPin = self.signupVC?.coreVC?.resettingPin == true
        do {
            if isResettingPin {
                if let mnemonic = self.signupVC?.mnemonicAwaitingPin {
                    // The mnemonic in the Keychain is unreadable.
                    // The user has entered the correct seed phrase.
                    // Overwrite the mnemonic in the Keychain.
                    try CacheManager.restoreUnreadableMnemonic(mnemonic)
                }
                try CacheManager.storePin(pin: previousPIN)
            } else if let mnemonic = self.signupVC?.mnemonicAwaitingPin {
                try CacheManager.storeWallet(mnemonic: mnemonic, pin: previousPIN)
            } else {
                self.showAlert(title: Language.getWord(withID: "error"), message: Language.getWord(withID: "mnemonicsavefail"), buttons: [.action(Language.getWord(withID: "okay")) { self.signupVC?.moveToPage(2, checkConnection: false) }])
                return
            }
        } catch CacheManager.WalletCreationError.walletExists {
            self.showAlert(title: Language.getWord(withID: "error"), message: Language.getWord(withID: "walletexists"), buttons: [.dismiss(Language.getWord(withID: "okay"))])
            return
        } catch {
            self.showAlert(title: Language.getWord(withID: "error"), message: Language.getWord(withID: "mnemonicsavefail"), buttons: [.dismiss(Language.getWord(withID: "okay"))])
            return
        }
        self.pinIsStored = true
        self.signupVC?.mnemonicAwaitingPin = nil
        CacheManager.resetFailedPinAttempts()
        
        self.coreVC!.didSignIn()
        self.signupVC?.coreVC?.resettingPin = false
        self.signupVC?.coreVC?.walletIsUnreadable = false
        self.signupVC?.coreVC?.pinIsMissing = false
        self.coreVC!.buyVC?.registerIbanVC?.dismiss(animated: true)
        self.coreVC!.buyVC?.parseIbanEntities(uponPageLaunch: false)
        self.coreVC!.fromSignupToHome()
    }
    
    override func prepare(for segue: UIStoryboardSegue, sender: Any?) {
        
        if segue.identifier == "Restore3ToPin" {
            if let pinVC = segue.destination as? PinViewController {
                pinVC.embeddingView = .restore3
                pinVC.upperViewController = self
                pinVC.coreVC = self.coreVC ?? self.signupVC?.coreVC
            }
        }
    }
    
}
