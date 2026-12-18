//
//  SendSwitch.swift
//  bittr
//
//  Created by Tom Melters on 02/07/2024.
//

import UIKit

extension SendViewController {
    
    func resetFields() {
        self.toTextField.text = nil
        self.amountTextField.text = nil
        self.didTapAvailable = false
        self.pendingLightningInvoice = ""
        self.pendingOnchainAddress = ""
        self.pendingOnchainAmount = 0
        self.clearPendingLnurlState()
        self.bitcoinQR = ""
        self.bitcoinQRInvoice = ""
    }
    
    func updateLabels() {
        
        // Update available amount
        self.setSendAllLabel()
        
        if self.onchainOrLightning == .onchain {
            self.viewRegular.layer.shadowOpacity = 0.1
            self.viewInstant.layer.shadowOpacity = 0
            self.viewRegular.backgroundColor = Colors.getColor("whiteorblue3")
            self.viewInstant.backgroundColor = Colors.getColor("white0.7orblue1")
        } else {
            self.viewRegular.layer.shadowOpacity = 0
            self.viewInstant.layer.shadowOpacity = 0.1
            self.viewRegular.backgroundColor = Colors.getColor("white0.7orblue1")
            self.viewInstant.backgroundColor = Colors.getColor("whiteorblue3")
        }
        
        self.updateVisibleRows()
    }
    
    func updateVisibleRows() {
        guard self.isViewLoaded else { return }
        
        self.updateAmountLock()
        
        let code = (self.toTextField.text ?? "").parsedPaymentCode()
        let showsAmount = code.bitcoinAddress != nil || code.lightningInvoice != nil || code.lnurl != nil
        let showsSwitch = showsAmount && !self.bitcoinQR.isEmpty
        
        // Like in Confirm, an entered code sits below its title.
        let hasText = !(self.toTextField.text ?? "").isEmpty
        self.toTitle.text = Language.getWord(withID: self.onchainOrLightning == .onchain ? "address" : "invoice")
        self.toTitle.isHidden = !hasText
        self.toTextField.accessibilityLabel = hasText ? nil : self.toTextField.placeholderLabel.text
        self.toTextField.textAlignment = hasText ? .left : .center
        if hasText {
            self.toTextField.textContainerInset = UIEdgeInsets(top: 16 + ceil(self.toTitle.font.lineHeight) + 10, left: 0, bottom: 13, right: 0)
        } else {
            let emptyInset = (50 - (self.toTextField.font?.lineHeight ?? 19)) / 2
            self.toTextField.textContainerInset = UIEdgeInsets(top: emptyInset + 1, left: 0, bottom: emptyInset - 1, right: 0)
        }
        self.toTextField.invalidateIntrinsicContentSize()
        
        let rows: [(view: UIView, shows: Bool)] = [(self.switchStack, showsSwitch), (self.switchQuestionMark, showsSwitch), (self.switchQuestionButton, showsSwitch), (self.amountStack, showsAmount), (self.availableStack, showsAmount)]
        let rowsChange = rows.contains { $0.shows == ($0.view.isHidden || $0.view.alpha == 0) }
        
        NSLayoutConstraint.deactivate([showsSwitch ? self.amountBelowAddress : self.amountBelowSwitch, showsAmount ? self.nextBelowAddress : self.nextBelowAvailable])
        NSLayoutConstraint.activate([showsSwitch ? self.amountBelowSwitch : self.amountBelowAddress, showsAmount ? self.nextBelowAvailable : self.nextBelowAddress])
        
        guard rowsChange, self.view.window != nil else {
            for row in rows {
                row.view.alpha = row.shows ? 1 : 0
                row.view.isHidden = !row.shows
            }
            self.view.layoutIfNeeded()
            self.checkContentViewHeight()
            return
        }
        
        for row in rows where row.shows && row.view.isHidden {
            row.view.alpha = 0
            row.view.isHidden = false
        }
        UIView.animate(withDuration: 0.25) {
            for row in rows { row.view.alpha = row.shows ? 1 : 0 }
            self.view.layoutIfNeeded()
            self.checkContentViewHeight()
        } completion: { _ in
            for row in rows where row.view.alpha == 0 { row.view.isHidden = true }
        }
    }
}
