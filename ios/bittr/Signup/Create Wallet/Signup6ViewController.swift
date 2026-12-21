//
//  Signup6ViewController.swift
//  bittr
//
//  Created by Tom Melters on 01/06/2023.
//

import UIKit

class Signup6ViewController: UIViewController, UITextFieldDelegate {

    // View for user to confirm their new pin.
    var coreVC:CoreViewController?
    weak var signupVC:SignupViewController?
    
    var previousPIN:String?
    private var walletIsStored = false
    
    override func viewDidLoad() {
        super.viewDidLoad()
    }
    
    func setPreviousPin() {
        
        if self.signupVC?.enteredPin != nil, self.signupVC!.enteredPin != "" {
            self.previousPIN = self.signupVC!.enteredPin
        }
    }
    
    func backButtonTapped() {
        
        self.signupVC?.enteredPin = ""
        self.signupVC?.moveToPage(7)
    }
    
    func nextButtonTapped(enteredPin:String) {
        
        guard !self.walletIsStored else { return }
        
        // Check whether the confirmed pin is correct.
        
        self.setPreviousPin()
        if let actualPreviousPin = self.previousPIN {
            if actualPreviousPin == enteredPin {
                // Pin is correct.
                
                guard let mnemonic = self.signupVC?.newMnemonicWords()?.joined(separator: " ") else { return }
                do {
                    try CacheManager.storeWallet(mnemonic: mnemonic, pin: actualPreviousPin)
                } catch {
                    let message = error as? CacheManager.WalletCreationError == .walletExists ? "walletexists" : "mnemonicsavefail"
                    self.showAlert(title: Language.getWord(withID: "error"), message: Language.getWord(withID: message), buttons: [.dismiss(Language.getWord(withID: "okay"))])
                    return
                }
                self.walletIsStored = true
                self.signupVC?.mnemonicAwaitingPin = nil
                
                self.signupVC?.coreVC?.didSignIn()
                self.signupVC?.coreVC?.bringBackHeldLoading()
                self.signupVC?.enteredPin = ""
                
                // Move to next page.
                self.signupVC?.moveToPage(9, checkConnection: false)
                
                // Count successful wallet creation.
                SentryManager.countMetric("app.launch.newwallet.success")
            } else {
                // Pin is incorrect.
                self.showAlert(id: TestID.Alert.incorrectPin, title: Language.getWord(withID: "incorrectpin"), message: Language.getWord(withID: "repeatnumber"), buttons: [.dismiss(Language.getWord(withID: "okay"))])
            }
        }
    }
    
    
    override func prepare(for segue: UIStoryboardSegue, sender: Any?) {
        
        if segue.identifier == "Signup6ToPin" {
            if let pinVC = segue.destination as? PinViewController {
                pinVC.embeddingView = .signup6
                pinVC.upperViewController = self
                pinVC.coreVC = self.coreVC ?? self.signupVC?.coreVC
            }
        }
    }
    
}
