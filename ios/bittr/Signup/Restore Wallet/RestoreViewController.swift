//
//  RestoreViewController.swift
//  bittr
//
//  Created by Tom Melters on 11/06/2023.
//

import UIKit
import LDKNode

class RestoreViewController: UIViewController, UITextFieldDelegate {

    // Restore an existing wallet.
    
    // Views and buttons.
    @IBOutlet weak var topLabel: UILabel!
    @IBOutlet weak var mnemonicView: UIView!
    @IBOutlet weak var restoreView: UIView!
    @IBOutlet weak var restoreButton: UIButton!
    @IBOutlet weak var cancelLabel: UILabel!
    @IBOutlet weak var cardView: UIView!
    @IBOutlet weak var imageContainer: UIView!
    @IBOutlet weak var articleButton: UIButton!
    
    // Text fields.
    @IBOutlet weak var mnemonic1: MnemonicTextField!
    @IBOutlet weak var mnemonic2: MnemonicTextField!
    @IBOutlet weak var mnemonic3: MnemonicTextField!
    @IBOutlet weak var mnemonic4: MnemonicTextField!
    @IBOutlet weak var mnemonic5: MnemonicTextField!
    @IBOutlet weak var mnemonic6: MnemonicTextField!
    @IBOutlet weak var mnemonic7: MnemonicTextField!
    @IBOutlet weak var mnemonic8: MnemonicTextField!
    @IBOutlet weak var mnemonic9: MnemonicTextField!
    @IBOutlet weak var mnemonic10: MnemonicTextField!
    @IBOutlet weak var mnemonic11: MnemonicTextField!
    @IBOutlet weak var mnemonic12: MnemonicTextField!
    
    @IBOutlet weak var scrollView: UIScrollView!
    @IBOutlet weak var contentView: UIView!
    @IBOutlet weak var contentViewBottom: NSLayoutConstraint!
    
    @IBOutlet weak var backgroundButton: UIButton!
    @IBOutlet weak var backgroundButton2: UIButton!
    @IBOutlet weak var backButton: UIButton!
    
    // Articles
    @IBOutlet weak var spinner1: UIActivityIndicatorView!
    @IBOutlet weak var articleImage: UIImageView!
    @IBOutlet weak var articleTitle: UILabel!
    let pageArticle1Slug = "wallet-recovery"
    var pageArticle1 = Article()
    
    // Remove wallet
    @IBOutlet weak var removeWalletStack: UIView!
    @IBOutlet weak var removeWalletStackHeight: NSLayoutConstraint!
    @IBOutlet weak var removeWalletLabel: UILabel!
    @IBOutlet weak var removeWalletButton: UIButton!
    
    // Restore button
    @IBOutlet weak var restoreButtonText: UILabel!
    @IBOutlet weak var restoreButtonSpinner: UIActivityIndicatorView!
    
    var coreVC:CoreViewController?
    weak var signupVC:SignupViewController?
    
    // No longer needed with inline autocomplete
    
    override func viewDidLoad() {
        super.viewDidLoad()

        // Test IDs
        self.topLabel.accessibilityIdentifier = TestID.Signup.Restore.topLabel
        self.restoreButton.accessibilityIdentifier = TestID.Signup.Restore.nextButton
        self.mnemonic1.accessibilityIdentifier = TestID.Signup.Restore.field1
        self.mnemonic2.accessibilityIdentifier = TestID.Signup.Restore.field2
        self.mnemonic3.accessibilityIdentifier = TestID.Signup.Restore.field3
        self.mnemonic4.accessibilityIdentifier = TestID.Signup.Restore.field4
        self.mnemonic5.accessibilityIdentifier = TestID.Signup.Restore.field5
        self.mnemonic6.accessibilityIdentifier = TestID.Signup.Restore.field6
        self.mnemonic7.accessibilityIdentifier = TestID.Signup.Restore.field7
        self.mnemonic8.accessibilityIdentifier = TestID.Signup.Restore.field8
        self.mnemonic9.accessibilityIdentifier = TestID.Signup.Restore.field9
        self.mnemonic10.accessibilityIdentifier = TestID.Signup.Restore.field10
        self.mnemonic11.accessibilityIdentifier = TestID.Signup.Restore.field11
        self.mnemonic12.accessibilityIdentifier = TestID.Signup.Restore.field12
        self.removeWalletButton.accessibilityIdentifier = TestID.Signup.Restore.removeWalletButton

        // Corner radii
        self.mnemonicView.layer.cornerRadius = 13
        self.mnemonicView.setShadow()
        self.restoreView.layer.cornerRadius = 8
        self.cardView.layer.cornerRadius = 8
        self.cardView.setShadow()
        self.imageContainer.layer.cornerRadius = 8
        
        // Button titles
        self.restoreButton.setTitle("", for: .normal)
        self.backgroundButton.setTitle("", for: .normal)
        self.backgroundButton2.setTitle("", for: .normal)
        self.backButton.setTitle("", for: .normal)
        self.articleButton.setTitle("", for: .normal)
        self.removeWalletButton.setTitle("", for: .normal)
        
        // Configure MnemonicTextField properties
        let textFields:[MnemonicTextField] = [self.mnemonic1, self.mnemonic2, self.mnemonic3, self.mnemonic4, self.mnemonic5, self.mnemonic6, self.mnemonic7, self.mnemonic8, self.mnemonic9, self.mnemonic10, self.mnemonic11, self.mnemonic12]
        
        for (index, textField) in textFields.enumerated() {
            textField.tag = index + 1
            textField.delegate = self
            textField.attributedPlaceholder = NSAttributedString(
                string: Language.getWord(withID: "enterword"),
                attributes: [NSAttributedString.Key.foregroundColor: UIColor.gray]
            )
            textField.returnKeyType = .next
        }
        
        if self.coreVC != nil, self.coreVC!.resettingPin {
            self.removeWalletStack.alpha = 1
            self.removeWalletStackHeight.constant = 45
            self.removeWalletLabel.alpha = 0.5
            
            // Without a PIN there's no PIN screen to go back to.
            if self.coreVC!.pinIsMissing {
                self.backButton.alpha = 0
                self.cancelLabel.alpha = 0
            }
        } else {
            self.removeWalletStack.alpha = 0
            self.removeWalletStackHeight.constant = 0
        }
        
        self.changeColors()
        self.setWords()
        self.pageArticle1 = self.setSignupArticle(articleSlug: self.pageArticle1Slug, coreVC: self.signupVC!.coreVC!, articleButton: self.articleButton, articleTitle: self.articleTitle, articleImage: self.articleImage, articleSpinner: self.spinner1) ?? Article()
        self.registerForTraitChanges([UITraitSceneCaptureState.self], action: #selector(updateMnemonicVisibility))
    }
    
    override func viewWillAppear(_ animated: Bool) {
        
        self.updateMnemonicVisibility()
        
        NotificationCenter.default.addObserver(self, selector: #selector(keyboardWillDisappear), name: UIResponder.keyboardWillHideNotification, object: nil)
        NotificationCenter.default.addObserver(self, selector: #selector(keyboardWillAppear), name: UIResponder.keyboardWillShowNotification, object: nil)
        NotificationCenter.default.addObserver(self, selector: #selector(changeColors), name: NSNotification.Name(rawValue: "changecolors"), object: nil)
    }
    
    @objc func updateMnemonicVisibility() {
        // Hide the entered words while the screen is being recorded or mirrored.
        let isCaptured = self.traitCollection.sceneCaptureState == .active
        guard self.mnemonicView.isHidden != isCaptured else { return }
        self.mnemonicView.isHidden = isCaptured
        if isCaptured {
            self.view.endEditing(true)
            self.showAlert(title: Language.getWord(withID: "becareful"), message: Language.getWord(withID: "mnemonichidden"), buttons: [.dismiss(Language.getWord(withID: "okay"))])
        }
    }
    
    @objc func keyboardWillDisappear() {
        
        NSLayoutConstraint.deactivate([self.contentViewBottom])
        self.contentViewBottom = NSLayoutConstraint(item: self.contentView!, attribute: .bottom, relatedBy: .equal, toItem: self.scrollView, attribute: .bottom, multiplier: 1, constant: 0)
        NSLayoutConstraint.activate([self.contentViewBottom])
        
        self.view.layoutIfNeeded()
    }
    
    @objc func keyboardWillAppear(_ notification:Notification) {
        
        if let keyboardSize = (notification.userInfo?[UIResponder.keyboardFrameEndUserInfoKey] as? NSValue)?.cgRectValue {
            
            let keyboardHeight = keyboardSize.height
            
            NSLayoutConstraint.deactivate([self.contentViewBottom])
            self.contentViewBottom = NSLayoutConstraint(item: self.contentView!, attribute: .bottom, relatedBy: .equal, toItem: self.scrollView, attribute: .bottom, multiplier: 1, constant: -keyboardHeight)
            NSLayoutConstraint.activate([self.contentViewBottom])
            
            self.view.layoutIfNeeded()
        }
    }
    
    func textFieldShouldReturn(_ textField: UITextField) -> Bool {
        
        // Check if this is a MnemonicTextField and handle suggestion acceptance
        if let mnemonicField = textField as? MnemonicTextField {
            if mnemonicField.acceptSuggestionOnReturn() {
                // Suggestion was accepted, move to next field
                moveToNextField(from: textField)
                return false
            }
        }
        
        // If this is the 12th field, trigger restore
        if textField.tag == 12 {
            restoreButtonTapped(restoreButton)
            return false
        }
        
        // No suggestion to accept, move to next field
        moveToNextField(from: textField)
        return false
    }
    
    private func moveToNextField(from currentField: UITextField) {
        // Try to find the next field by tag
        if let nextField = currentField.superview?.superview?.superview?.viewWithTag(currentField.tag + 1) as? UITextField {
            _ = nextField.becomeFirstResponder()
        } else {
            // If no next field found, try to find it by looking at the text field order
            let textFields = [mnemonic1, mnemonic2, mnemonic3, mnemonic4, mnemonic5, mnemonic6, 
                             mnemonic7, mnemonic8, mnemonic9, mnemonic10, mnemonic11, mnemonic12]
            
            if let currentIndex = textFields.firstIndex(where: { $0 == currentField }),
               currentIndex + 1 < textFields.count {
                _ = textFields[currentIndex + 1]?.becomeFirstResponder()
            } else {
                currentField.resignFirstResponder()
            }
        }
    }
    
    @IBAction func restoreButtonTapped(_ sender: UIButton) {
        self.view.endEditing(true)
        guard !self.restoreButtonSpinner.isAnimating else { return }
        guard !self.mnemonicView.isHidden else {
            self.showAlert(title: Language.getWord(withID: "becareful"), message: Language.getWord(withID: "mnemonichidden"), buttons: [.dismiss(Language.getWord(withID: "okay"))])
            return
        }
        guard let coreVC = self.coreVC else {
            Log.info("CoreVC is nil.")
            self.resetWithError(Language.getWord(withID: "restorewalleterror"))
            return
        }
        
        // Start spinner.
        self.restoreButtonText.alpha = 0
        self.restoreButtonSpinner.startAnimating()
        
        // Construct mnemonic.
        let enteredWords = [self.mnemonic1.text, self.mnemonic2.text, self.mnemonic3.text, self.mnemonic4.text, self.mnemonic5.text, self.mnemonic6.text, self.mnemonic7.text, self.mnemonic8.text, self.mnemonic9.text, self.mnemonic10.text, self.mnemonic11.text, self.mnemonic12.text].map {
            ($0 ?? "").trimmingCharacters(in: .whitespacesAndNewlines).replacingOccurrences(of: " ", with: "").lowercased()
        }
        guard !enteredWords.contains(where: \.isEmpty) else {
            self.resetWithError(Language.getWord(withID: "incompletephrase2"))
            return
        }
        let enteredMnemonic = enteredWords.joined(separator: " ")
        
        // Make sure the entered seed phrase is valid.
        guard enteredMnemonic.isValidMnemonic() else {
            // The entered seed phrase is invalid.
            self.resetWithError(Language.getWord(withID: "invalidphrase2"))
            return
        }
        
        // Check whether this is a PIN reset or wallet restoration.
        if coreVC.resettingPin {
            Log.info("PIN reset mode detected.")
            
            // Get current mnemonic.
            let currentMnemonic:String?
            do {
                currentMnemonic = try CacheManager.readMnemonic()
            } catch {
                Log.info("Keychain cannot be read.")
                
                // Check whether we already knew the Keychain is unreadable.
                guard coreVC.walletIsUnreadable else {
                    // The Keychain wasn't unreadable until now. Alert the user.
                    self.resetWithKeychainUnavailable(sender)
                    return
                }
                
                // Check whether the wallet contains Lightning data.
                guard LightningStorage.hasLightningState() else {
                    // The wallet on the device doesn't have a Lightning state.
                    // We cannot verify the entered mnemonic against LDK Node's lightning data.
                    // Prompt the user to remove their wallet. There's no Lightning channel.
                    self.resetWithError(Language.getWord(withID: "unreadablephraseunchecked"))
                    return
                }
                
                // Verify that the entered mnemonic matches LDK Node's lightning data for this wallet.
                DispatchQueue.global(qos: .userInitiated).async {
                    let owner = BitcoinManager.shared.lightningStateOwner(of: enteredMnemonic)
                    DispatchQueue.main.async {
                        guard owner != .unknown else {
                            self.resetWithError(Language.getWord(withID: "unreadablephraseunknown"))
                            return
                        }
                        guard owner == .thisWallet else {
                            Log.info("Entered mnemonic doesn't belong to the wallet on this device.")
                            // Prompt the user to enter the correct seed phrase, or remove their wallet.
                            self.resetWithError(Language.getWord(withID: "unreadablephrasemismatch"))
                            return
                        }
                        Log.info("Entered mnemonic belongs to the wallet on this device.")
                        // Proceed to PIN reset.
                        
                        self.signupVC?.mnemonicAwaitingPin = enteredMnemonic
                        self.restoreButtonSpinner.stopAnimating()
                        self.restoreButtonText.alpha = 1
                        self.signupVC?.moveToPage(1, checkConnection: false)
                    }
                }
                return
            }
            guard let currentMnemonic else {
                Log.info("No existing mnemonic is available.")
                self.resetWithError(Language.getWord(withID: "nowalletondevice"))
                return
            }
            
            // Check whether entered mnemonic is correct.
            guard currentMnemonic == enteredMnemonic else {
                Log.info("Entered mnemonic is incorrect.")
                self.resetWithError(Language.getWord(withID: "forgotpin3"))
                return
            }
            Log.info("Correct mnemonic has been entered.")
            
        } else {
            Log.info("Wallet restore mode detected.")
            do {
                try CacheManager.ensureNoWalletExists()
            } catch CacheManager.WalletCreationError.walletExists {
                self.resetWithError(Language.getWord(withID: "walletexists"))
                return
            } catch {
                self.resetWithKeychainUnavailable(sender)
                return
            }
            self.signupVC?.mnemonicAwaitingPin = enteredMnemonic
        }
        
        // Stop animation.
        self.restoreButtonSpinner.stopAnimating()
        self.restoreButtonText.alpha = 1
        
        // Proceed to next page.
        self.signupVC?.moveToPage(1, checkConnection: false)
    }
    
    func resetWithError(_ message:String) {
        self.restoreButtonSpinner.stopAnimating()
        self.restoreButtonText.alpha = 1
        self.showAlert(title: Language.getWord(withID: "oops"), message: message, buttons: [.dismiss(Language.getWord(withID: "okay"))])
    }
    
    func resetWithKeychainUnavailable(_ sender:UIButton) {
        self.restoreButtonSpinner.stopAnimating()
        self.restoreButtonText.alpha = 1
        self.coreVC?.showKeychainUnavailableAlert(retry: { self.restoreButtonTapped(sender) })
    }
    
    @IBAction func backButtonTapped(_ sender: UIButton) {
        self.view.endEditing(true)
        guard !self.restoreButtonSpinner.isAnimating else { return }
        
        if self.signupVC == nil {
            return
        } else if self.signupVC!.coreVC == nil {
            return
        } else if self.signupVC!.coreVC!.resettingPin {
            // We're resetting the device PIN.
            self.signupVC!.coreVC!.pinContainerView.alpha = 1
            self.signupVC!.coreVC!.resettingPin = false
            self.signupVC!.mnemonicAwaitingPin = nil
            self.signupVC!.coreVC!.walletIsUnreadable = false
            // Go back from SignupVC to PinVC.
            let coreVC = self.signupVC!.coreVC!
            coreVC.showPin {
                if CacheManager.mnemonicIsUnreadable() {
                    // Recheck mnemonic readability when returning to PinVC.
                    coreVC.checkWalletAvailability()
                }
            }
        } else {
            // We're restoring an existing wallet.
            self.signupVC!.mnemonicAwaitingPin = nil
            self.signupVC!.moveToPage(3)
        }
    }
    
    @IBAction func removeWalletButtonTapped(_ sender: UIButton) {
        guard !self.restoreButtonSpinner.isAnimating else { return }
        self.coreVC!.restoreWalletTapped()
    }
    
    @IBAction func backgroundButtonTapped(_ sender: UIButton) {
        self.view.endEditing(true)
    }
    
    @IBAction func articleButtonTapped(_ sender: UIButton) {
        if let slug = sender.boundString {
            self.coreVC!.launchArticle(articleTag: slug)
        }
    }
    
    @objc func changeColors() {
        
        self.topLabel.textColor = Colors.getColor("blackorwhite")
        self.cancelLabel.textColor = Colors.getColor("transparentblack")

    }
    
    func setWords() {
        
        self.topLabel.text = Language.getWord(withID: "enterrecoveryphrase")
        if self.coreVC != nil, self.coreVC!.resettingPin {
            self.restoreButtonText.text = Language.getWord(withID: "resetpin")
        } else {
            self.restoreButtonText.text = Language.getWord(withID: "restorewallet")
        }
        self.cancelLabel.text = Language.getWord(withID: "cancel")
        self.removeWalletLabel.text = Language.getWord(withID: "removewalletfromdevice")
    }
    
    // MARK: - UITextFieldDelegate
    
    func textFieldDidBeginEditing(_ textField: UITextField) {
        // Clear any existing suggestions when starting to edit
        if let mnemonicField = textField as? MnemonicTextField {
            mnemonicField.clearSuggestion()
        }
    }
    
    func textFieldDidEndEditing(_ textField: UITextField) {
        // Clear suggestions when done editing
        if let mnemonicField = textField as? MnemonicTextField {
            mnemonicField.clearSuggestion()
        }
    }
    
}
