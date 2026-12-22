//
//  SendVCTextFields.swift
//  bittr
//
//  Created by Tom Melters on 9/15/25.
//

import UIKit

class SendToTextView: UITextView {
    // Handle pasting in the Address/Invoice field similarly as the Paste/Scan buttons.
    var onPaste: ((String) -> Void)?
    var onTextChange: (() -> Void)?
    let placeholderLabel = UILabel()
    // Shows a code as Confirm does until the field is tapped.
    let groupedLabel = UILabel()
    private var plainTextColor: UIColor?
    private var groupedWidth: CGFloat = 0
    private var isBeingEdited = false
    
    override var text: String! {
        didSet { self.textDidChange() }
    }
    
    override var textColor: UIColor? {
        get { self.plainTextColor ?? super.textColor }
        set {
            self.plainTextColor = newValue
            self.updateGrouping()
        }
    }
    
    required init?(coder: NSCoder) {
        super.init(coder: coder)
        self.textContainer.lineFragmentPadding = 0
        self.placeholderLabel.font = self.font
        self.placeholderLabel.textAlignment = self.textAlignment
        self.addSubview(self.placeholderLabel)
        self.groupedLabel.numberOfLines = 0
        self.groupedLabel.isHidden = true
        self.groupedLabel.isAccessibilityElement = false
        self.addSubview(self.groupedLabel)
        NotificationCenter.default.addObserver(self, selector: #selector(self.textDidChange), name: UITextView.textDidChangeNotification, object: self)
    }
    
    override func layoutSubviews() {
        super.layoutSubviews()
        self.placeholderLabel.frame = self.bounds.inset(by: self.textContainerInset)
        if self.bounds.width != self.groupedWidth { self.updateGrouping() }
        self.groupedLabel.frame = CGRect(x: self.textContainerInset.left, y: self.textContainerInset.top, width: self.groupedTextWidth, height: self.groupedTextHeight)
    }
    
    override var intrinsicContentSize: CGSize {
        let size = super.intrinsicContentSize
        guard !self.groupedLabel.isHidden else { return size }
        return CGSize(width: size.width, height: self.textContainerInset.top + self.groupedTextHeight + self.textContainerInset.bottom)
    }
    
    // The full code is laid out before the keyboard scrolls to it.
    @discardableResult override func becomeFirstResponder() -> Bool {
        self.isBeingEdited = true
        self.updateGrouping()
        self.onTextChange?()
        let didBecome = super.becomeFirstResponder()
        if !didBecome {
            self.isBeingEdited = false
            self.updateGrouping()
            self.onTextChange?()
        }
        return didBecome
    }
    
    @discardableResult override func resignFirstResponder() -> Bool {
        let didResign = super.resignFirstResponder()
        if didResign { self.isBeingEdited = false }
        self.updateGrouping()
        self.onTextChange?()
        return didResign
    }
    
    @objc func textDidChange() {
        self.placeholderLabel.isHidden = !(self.text ?? "").isEmpty
        self.updateGrouping()
        self.onTextChange?()
    }
    
    private var groupedTextWidth: CGFloat {
        self.bounds.width - self.textContainerInset.left - self.textContainerInset.right
    }
    
    private var groupedTextHeight: CGFloat {
        guard let grouped = self.groupedLabel.attributedText else { return 0 }
        return ceil(grouped.boundingRect(with: CGSize(width: self.groupedTextWidth, height: .greatestFiniteMagnitude), options: [.usesLineFragmentOrigin, .usesFontLeading], context: nil).height)
    }
    
    private func updateGrouping() {
        let entered = (self.text ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        let lines = self.isBeingEdited || self.isFirstResponder || self.groupedTextWidth <= 0 ? nil : entered.groupedLines()
        self.groupedWidth = self.bounds.width
        
        if let lines {
            self.groupedLabel.attributedText = entered.inGroupsOfFour(width: self.groupedTextWidth, lines: lines, font: .monospacedSystemFont(ofSize: 15, weight: .medium), color: self.plainTextColor ?? .black)
        } else {
            self.groupedLabel.attributedText = nil
        }
        self.groupedLabel.isHidden = lines == nil
        super.textColor = lines == nil ? self.plainTextColor : .clear
        self.invalidateIntrinsicContentSize()
        self.setNeedsLayout()
    }
    
    override func paste(_ sender: Any?) {
        if let onPaste, let pasted = UIPasteboard.general.string, pasted.parsedPaymentCode().isRecognized {
            onPaste(pasted)
        } else {
            super.paste(sender)
        }
    }
}

private extension String {
    
    // As on Confirm: an address shows whole, an invoice or LNURL in three lines, and a lightning address as typed.
    func groupedLines() -> Int? {
        let code = self.parsedPaymentCode()
        if let address = code.bitcoinAddress, address == self { return .max }
        if let lightning = code.lightningInvoice ?? code.lnurl, lightning == self.lowercased(), !self.isValidEmail() { return 3 }
        return nil
    }
}

extension SendViewController {
    
    func textFieldShouldBeginEditing(_ textField: UITextField) -> Bool {
        if textField == self.amountTextField, let invoiceAmount = self.invoiceAmount {
            self.showInvoiceAmountFixed(invoiceAmount)
            return false
        }
        return true
    }
    
    func textField(_ textField: UITextField, shouldChangeCharactersIn range: NSRange, replacementString string: String) -> Bool {
        // Reset didTapAvailable boolean upon manual changes.
        if textField == self.amountTextField { self.didTapAvailable = false }
        return true
    }
    
    func textView(_ textView: UITextView, shouldChangeTextIn range: NSRange, replacementText text: String) -> Bool {
        // The return key confirms the code instead of starting a new line.
        if text == "\n" {
            self.confirmEnteredCode()
            return false
        }
        self.clearPendingLnurlState()
        self.bitcoinQR = ""
        self.bitcoinQRInvoice = ""
        self.toTextIsTyped = true
        return true
    }
    
    func textViewDidChange(_ textView: UITextView) {
        // A typed code decides between onchain and lightning, as the switch only shows for a combined QR.
        let code = (textView.text ?? "").parsedPaymentCode()
        let typedKind: OnchainOrLightning? = (code.lightningInvoice != nil || code.lnurl != nil) ? .lightning : (code.bitcoinAddress != nil ? .onchain : nil)
        if let typedKind, typedKind != self.onchainOrLightning {
            self.didTapAvailable = false
            self.onchainOrLightning = typedKind
            self.updateLabels()
        }
    }
    
    func confirmEnteredCode() {
        let enteredText = (self.toTextField.text ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        
        // Check if we can parse entered text successfully.
        let paymentCode = enteredText.parsedPaymentCode()
        guard paymentCode.isRecognized else {
            self.view.endEditing(true)
            return
        }
        
        if self.toTextIsTyped {
            // Update switch and labels.
            self.pasteCode(enteredText)
        } else {
            self.view.endEditing(true)
            // An LNURL from another app, or one whose request failed.
            if let lnurl = paymentCode.lnurl, self.pendingLNURLCallback == nil, self.pendingWithdrawCallback == nil {
                self.handleLNURL(code: lnurl)
                return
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
    }
    
    func textFieldShouldReturn(_ textField: UITextField) -> Bool {
        if textField == self.amountTextField {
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
