//
//  SendVCTextFields.swift
//  bittr
//
//  Created by Tom Melters on 9/15/25.
//

import UIKit

class SendToTextField: UITextField {
    // Handle pasting in the Address/Invoice text field similarly as the Paste/Scan buttons.
    var onPaste: ((String) -> Void)?
    override func paste(_ sender: Any?) {
        if let onPaste, let pasted = UIPasteboard.general.string, pasted.parsedPaymentCode().isRecognized {
            onPaste(pasted)
        } else {
            super.paste(sender)
        }
    }
}

extension SendViewController {
    
    func textField(_ textField: UITextField, shouldChangeCharactersIn range: NSRange, replacementString string: String) -> Bool {
        // Reset didTapAvailable boolean upon manual changes.
        if textField == self.amountTextField { self.didTapAvailable = false }
        if textField == self.toTextField {
            self.clearPendingLnurlState()
            self.bitcoinQR = ""
            self.toTextIsTyped = true
        }
        return true
    }
    
    func textFieldShouldReturn(_ textField: UITextField) -> Bool {
        // Same logic as doneButtonTapped for return key
        if textField == self.toTextField {
            let enteredText = (textField.text ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
            
            // Check if we can parse entered text successfully.
            let paymentCode = enteredText.parsedPaymentCode()
            guard paymentCode.isRecognized else {
                // Move to Amount field.
                self.amountTextField.becomeFirstResponder()
                return true
            }
            
            if self.toTextIsTyped {
                // Update switch and labels.
                self.pasteCode(enteredText)
            } else {
                self.view.endEditing(true)
                // An LNURL from another app, or one whose request failed.
                if let lnurl = paymentCode.lnurl, self.pendingLNURLCallback == nil, self.pendingWithdrawCallback == nil {
                    self.handleLNURL(code: lnurl)
                    return true
                }
            }
            let handledCode = self.toTextField.text ?? ""
            let handledInvoice = handledCode.bolt11Invoice()
            if handledInvoice?.amountMilliSatoshis() != nil {
                // Invoice with amount. Proceed to Confirm page.
                self.checkSendLightning()
            } else if handledInvoice != nil || (self.onchainOrLightning == .onchain && !handledCode.isEmpty) {
                // Invoice without amount, or onchain address.
                self.amountTextField.becomeFirstResponder()
            } else if handledCode.bolt12Offer() != nil {
                self.checkSendLightning()
            }
            return true
            
        } else if textField == self.amountTextField {
            self.nextButtonTapped(self.nextButton)
            return true
        }
        return false
    }
    
    func createAmountInputAccessoryView() -> UIView {
        let containerView = UIView(frame: CGRect(x: 0, y: 0, width: UIScreen.main.bounds.width, height: 44))
        containerView.backgroundColor = Colors.getColor("whiteorblue3")
        
        let toolbar = UIToolbar(frame: containerView.bounds)
        toolbar.translatesAutoresizingMaskIntoConstraints = false
        toolbar.backgroundColor = .clear
        
        // Currency selection buttons
        let btcButton = UIBarButtonItem(title: "BTC", style: .plain, target: self, action: #selector(selectBTCCurrency))
        let satsButton = UIBarButtonItem(title: "Sats", style: .plain, target: self, action: #selector(selectSatsCurrency))
        let currencyButton = UIBarButtonItem(title: CacheStore.value(for: CacheKeys.currency) ?? "EUR", style: .plain, target: self, action: #selector(selectFiatCurrency))
        
        // Style the buttons with better contrast for dark mode
        // Force black color for better visibility in dark mode
        let buttonColor = UIColor.black
        btcButton.tintColor = buttonColor
        satsButton.tintColor = buttonColor
        currencyButton.tintColor = buttonColor
        
        let flexSpace = UIBarButtonItem(barButtonSystemItem: .flexibleSpace, target: nil, action: nil)
        let doneButton = UIBarButtonItem(title: Language.getWord(withID: "done"), style: .done, target: self, action: #selector(doneButtonTapped))
        doneButton.tintColor = buttonColor
        
        toolbar.items = [btcButton, satsButton, currencyButton, flexSpace, doneButton]
        
        containerView.addSubview(toolbar)
        
        NSLayoutConstraint.activate([
            toolbar.leadingAnchor.constraint(equalTo: containerView.leadingAnchor),
            toolbar.trailingAnchor.constraint(equalTo: containerView.trailingAnchor),
            toolbar.topAnchor.constraint(equalTo: containerView.topAnchor),
            toolbar.bottomAnchor.constraint(equalTo: containerView.bottomAnchor)
        ])
        
        return containerView
    }
    
    @objc func selectBTCCurrency() { self.selectCurrency(.bitcoin) }
    @objc func selectSatsCurrency() { self.selectCurrency(.satoshis) }
    @objc func selectFiatCurrency() { self.selectCurrency(.currency) }
}
