//
//  AlertManager.swift
//  bittr
//
//  Created by Tom Melters on 04/03/2025.
//

import UIKit
import ObjectiveC.runtime

private struct AlertManagerAssociatedKeys {
    static var alertPresenter: UInt8 = 0
}

private class OverlayView: UIView {
    // The overlay's own bottom pin, pushed down to slide it off-screen.
    var bottomConstraint: NSLayoutConstraint?
    // The card that slid up inside it.
    var card: UIView?
    // Set the moment it starts sliding out.
    var isDismissing = false
    // Runs once, when the card is replaced or starts sliding out.
    var whenCardIsGone: (() -> Void)?
    // Drops the current card so a replacement can be built into this same overlay.
    func discardCard() {
        card?.removeFromSuperview()
        card = nil
        cardIsGone()
    }
    func cardIsGone() {
        let whenGone = whenCardIsGone
        whenCardIsGone = nil
        whenGone?()
    }
}

private final class AlertOverlayView: OverlayView {
    // Keyboard observers a text field alert registered, torn down on dismissal.
    var keyboardObserverTokens: [NSObjectProtocol]?
    
    func stopObservingKeyboard() {
        keyboardObserverTokens?.forEach { NotificationCenter.default.removeObserver($0) }
        keyboardObserverTokens = nil
    }
}

private final class LoadingOverlayView: OverlayView {
    // Held so a second showLoading can swap the message in place.
    weak var messageLabel: UILabel?
}

private extension UIView {
    var liveAlertOverlay: AlertOverlayView? {
        subviews.compactMap { $0 as? AlertOverlayView }.first { !$0.isDismissing }
    }
}

// Alerts and loading cards for Core that are still on their way in.
private var coreOverlaysArriving = 0

private final class WeakController {
    weak var controller: UIViewController?
    init(_ controller: UIViewController?) { self.controller = controller }
}

private extension UIViewController {
    var alertHost: UIViewController {
        var host = self
        while let parent = host.parent { host = parent }
        return host
    }
    var alertPresenter: UIViewController? {
        get { (objc_getAssociatedObject(self, &AlertManagerAssociatedKeys.alertPresenter) as? WeakController)?.controller }
        set { objc_setAssociatedObject(self, &AlertManagerAssociatedKeys.alertPresenter, WeakController(newValue), .OBJC_ASSOCIATION_RETAIN_NONATOMIC) }
    }
}

protocol OnchainSyncFailureReporting: UIViewController {
    // Adopted by SendVC and SwapVC.
    var bdkSpinner: UIActivityIndicatorView! { get }
}

extension OnchainSyncFailureReporting {
    // Stops the on-chain sync spinner and tells the user the on-chain sync failed.
    func presentOnchainSyncFailedAlert() {
        DispatchQueue.main.async {
            self.bdkSpinner.stopAnimating()
            let timedOut = BitcoinManager.shared.bdkFullScanTimedOut
            // Replace the "syncing" alert (if still visible) with the failure alert.
            self.hideAlert()
            self.showAlert(title: Language.getWord(withID: "onchainsyncfailedtitle"), message: Language.getWord(withID: timedOut ? "onchainsynctimedout" : "onchainsyncfailed"), buttons: [.dismiss(Language.getWord(withID: "okay"))])
        }
    }
}

// MARK: - Shared chrome

// The dimming background and the card that slides up inside it.
private struct AlertChrome {
    let overlay: OverlayView
    let card: UIView
    let cardTop: NSLayoutConstraint
    let cardBottom: NSLayoutConstraint
}

private extension UIViewController {
    
    // Builds the background + card and pins them, with the card parked off-screen below.
    func makeAlertChrome(_ overlay: OverlayView, on host: UIViewController, cardColor: UIColor) -> AlertChrome {
        
        if overlay.superview == nil {
            overlay.translatesAutoresizingMaskIntoConstraints = false
            overlay.backgroundColor = UIColor(red: 0, green: 0, blue: 0, alpha: 0)
            host.view.addSubview(overlay)
            
            let overlayBottom = overlay.bottomAnchor.constraint(equalTo: host.view.bottomAnchor)
            overlay.bottomConstraint = overlayBottom
            NSLayoutConstraint.activate([
                overlay.topAnchor.constraint(equalTo: host.view.topAnchor),
                overlay.leadingAnchor.constraint(equalTo: host.view.leadingAnchor),
                overlay.trailingAnchor.constraint(equalTo: host.view.trailingAnchor),
                overlayBottom
            ])
        }
        
        let card = UIView()
        card.translatesAutoresizingMaskIntoConstraints = false
        card.backgroundColor = cardColor
        card.layer.cornerRadius = 13
        card.setShadow()
        card.clipsToBounds = false
        overlay.addSubview(card)
        overlay.card = card
        
        let cardTop = card.topAnchor.constraint(equalTo: overlay.bottomAnchor)
        let cardBottom = card.bottomAnchor.constraint(equalTo: overlay.bottomAnchor)
        NSLayoutConstraint.activate([
            card.leadingAnchor.constraint(equalTo: overlay.leadingAnchor, constant: 10),
            card.trailingAnchor.constraint(equalTo: overlay.trailingAnchor, constant: -10),
            card.heightAnchor.constraint(lessThanOrEqualToConstant: host.view.bounds.height),
            cardTop
        ])
        
        return AlertChrome(overlay: overlay, card: card, cardTop: cardTop, cardBottom: cardBottom)
    }
    
    // The bell icon + lowercased title row.
    @discardableResult
    func addAlertHeader(to card: UIView, title: String, trailingLimit: UIView?) -> UIImageView {
        
        let alertIcon = UIImageView()
        alertIcon.translatesAutoresizingMaskIntoConstraints = false
        alertIcon.contentMode = .scaleAspectFit
        alertIcon.image = UIImage(named: CacheManager.darkModeIsOn() ? "iconbellyellow" : "iconbellwhite")
        card.addSubview(alertIcon)
        
        let headerLabel = UILabel()
        headerLabel.translatesAutoresizingMaskIntoConstraints = false
        headerLabel.numberOfLines = 1
        headerLabel.font = UIFont(name: "Gilroy-Bold", size: 18)
        headerLabel.text = title.lowercased()
        headerLabel.textColor = Colors.getColor("whiteoryellow")
        card.addSubview(headerLabel)
        
        NSLayoutConstraint.activate([
            alertIcon.topAnchor.constraint(equalTo: card.topAnchor, constant: 19),
            alertIcon.leadingAnchor.constraint(equalTo: card.leadingAnchor, constant: 20),
            alertIcon.heightAnchor.constraint(equalToConstant: 17),
            alertIcon.widthAnchor.constraint(equalToConstant: 17),
            headerLabel.centerYAnchor.constraint(equalTo: alertIcon.centerYAnchor),
            headerLabel.leadingAnchor.constraint(equalTo: alertIcon.trailingAnchor, constant: 10)
        ])
        if let trailingLimit = trailingLimit {
            headerLabel.trailingAnchor.constraint(lessThanOrEqualTo: trailingLimit.trailingAnchor, constant: -20).isActive = true
        }
        return alertIcon
    }
    
    // One alert button: the rounded, shadowed plate with its centred label.
    func makeAlertButton(title: String, index: Int, handler: @escaping () -> Void) -> UIButton {
        
        let button = UIButton(type: .custom)
        button.translatesAutoresizingMaskIntoConstraints = false
        button.backgroundColor = Colors.getColor("white0.7orblue1")
        button.layer.cornerRadius = 8
        button.setShadow()
        button.clipsToBounds = false
        button.accessibilityLabel = title
        button.accessibilityIdentifier = TestID.Alert.buttonAt(index)
        button.addAction(UIAction { _ in handler() }, for: .touchUpInside)
        
        // The title wraps when it doesn't fit on one line.
        let buttonLabel = UILabel()
        buttonLabel.translatesAutoresizingMaskIntoConstraints = false
        buttonLabel.numberOfLines = 0
        buttonLabel.font = UIFont(name: "Gilroy-Bold", size: 16)
        buttonLabel.text = title
        buttonLabel.textColor = Colors.getColor("blackorwhite")
        buttonLabel.textAlignment = .center
        buttonLabel.isAccessibilityElement = false
        buttonLabel.setContentCompressionResistancePriority(.defaultHigh, for: .vertical)
        button.addSubview(buttonLabel)
        
        // A one-line title keeps the 40pt plate, and a wrapped one grows it.
        let preferredHeight = button.heightAnchor.constraint(equalToConstant: 40)
        preferredHeight.priority = .defaultLow
        
        NSLayoutConstraint.activate([
            preferredHeight,
            button.heightAnchor.constraint(greaterThanOrEqualToConstant: 40),
            buttonLabel.centerYAnchor.constraint(equalTo: button.centerYAnchor, constant: 1),
            buttonLabel.topAnchor.constraint(greaterThanOrEqualTo: button.topAnchor, constant: 10),
            buttonLabel.leadingAnchor.constraint(equalTo: button.leadingAnchor, constant: 10),
            buttonLabel.trailingAnchor.constraint(equalTo: button.trailingAnchor, constant: -10)
        ])
        return button
    }
    
    // makeAlertButton's plate, but with a label that wraps — for a button whose
    // title is the sentence being agreed to rather than a one-word verb.
    func makeWrappingAlertButton(title: String, identifier: String, handler: @escaping () -> Void) -> UIButton {

        let button = UIButton(type: .custom)
        button.translatesAutoresizingMaskIntoConstraints = false
        button.backgroundColor = Colors.getColor("white0.7orblue1")
        button.layer.cornerRadius = 8
        button.setShadow()
        button.clipsToBounds = false
        button.accessibilityLabel = title
        button.accessibilityIdentifier = identifier
        button.addAction(UIAction { _ in handler() }, for: .touchUpInside)

        let buttonLabel = UILabel()
        buttonLabel.translatesAutoresizingMaskIntoConstraints = false
        buttonLabel.numberOfLines = 0
        buttonLabel.font = UIFont(name: "Gilroy-Bold", size: 16)
        buttonLabel.text = title
        buttonLabel.textColor = Colors.getColor("blackorwhite")
        buttonLabel.textAlignment = .center
        buttonLabel.isAccessibilityElement = false
        button.addSubview(buttonLabel)

        NSLayoutConstraint.activate([
            button.heightAnchor.constraint(greaterThanOrEqualToConstant: 40),
            buttonLabel.topAnchor.constraint(equalTo: button.topAnchor, constant: 10),
            buttonLabel.bottomAnchor.constraint(equalTo: button.bottomAnchor, constant: -10),
            buttonLabel.leadingAnchor.constraint(equalTo: button.leadingAnchor, constant: 15),
            buttonLabel.trailingAnchor.constraint(equalTo: button.trailingAnchor, constant: -15)
        ])
        return button
    }

    // The slide-up.
    func slideIn(_ chrome: AlertChrome, on host: UIViewController, completion: (() -> Void)? = nil) {
        
        host.view.layoutIfNeeded()
        
        UIView.animate(withDuration: 0.5, delay: 0, usingSpringWithDamping: 0.7, initialSpringVelocity: 0, options: [], animations: {
            chrome.overlay.backgroundColor = UIColor(red: 0, green: 0, blue: 0, alpha: 0.5)
            chrome.cardTop.isActive = false
            chrome.cardBottom.constant = -host.view.safeAreaInsets.bottom
            chrome.cardBottom.isActive = true
            host.view.layoutIfNeeded()
        }) { _ in
            completion?()
        }
    }
    
    // Slides a chrome view back down and removes it.
    func slideOut(_ overlay: OverlayView, from host: UIViewController) {
        
        overlay.isDismissing = true
        overlay.cardIsGone()
        guard let card = overlay.card, let bottom = overlay.bottomConstraint else {
            overlay.removeFromSuperview()
            return
        }
        UIView.animate(withDuration: 0.3, delay: 0, options: .curveEaseInOut, animations: {
            overlay.backgroundColor = UIColor(red: 0, green: 0, blue: 0, alpha: 0)
            bottom.constant = card.frame.height + host.view.safeAreaInsets.bottom
            host.view.layoutIfNeeded()
        }) { _ in
            overlay.removeFromSuperview()
        }
    }
}

// One button in an alert: its title and what pressing it does.
struct AlertButton {
    
    let title: String
    let action: (() -> Void)?
    let backsOut: Bool
    
    // A button that backs out of the alert, as the x does too.
    static func dismiss(_ title: String, _ handler: (() -> Void)? = nil) -> AlertButton {
        AlertButton(title: title, action: handler, backsOut: true)
    }
    
    // A button that closes the alert and then does something.
    static func action(_ title: String, _ handler: @escaping () -> Void) -> AlertButton {
        AlertButton(title: title, action: handler, backsOut: false)
    }
}

// MARK: - Alerts

extension UIViewController {
    
    // `id` names *which* alert this is (TestID.Alert.…), set on the card so a
    // flow can assert `id: "alert.lowFee"` instead of matching its wording. It
    // goes on the card rather than the overlay because replacing a live alert
    // reuses the overlay and rebuilds only the card — the id has to travel with
    // the content, or a replaced alert keeps answering to its predecessor's id.
    func showAlert(presentingController:UIViewController? = nil, id:String? = nil, title:String, message:String, buttons:[AlertButton], whenGone:(() -> Void)? = nil) {

        let host = presentingController ?? self.alertHost
        
        self.alertPresenter = host
        
        let backOutButton = buttons.first { $0.backsOut }
        let isDismissable = backOutButton != nil
        
        let isForCore = host is CoreViewController && Thread.isMainThread
        if isForCore { coreOverlaysArriving += 1 }
        DispatchQueue.main.async {
            if isForCore { coreOverlaysArriving -= 1 }
            // Check whether some alert is already active.
            let live = host.view.liveAlertOverlay
            live?.stopObservingKeyboard()
            live?.discardCard()
            
            let chrome = self.makeAlertChrome(live ?? AlertOverlayView(), on: host, cardColor: Colors.getColor("yelloworblue2"))
            chrome.overlay.whenCardIsGone = whenGone
            let card = chrome.card
            card.accessibilityIdentifier = id

            let alertIcon = self.addAlertHeader(to: card, title: title, trailingLimit: nil)
            
            // Close image
            let closeIcon = UIImageView()
            closeIcon.translatesAutoresizingMaskIntoConstraints = false
            closeIcon.contentMode = .scaleAspectFit
            closeIcon.image = UIImage(named: CacheManager.darkModeIsOn() ? "iconcloseyellow" : "iconclosewhite")
            closeIcon.alpha = isDismissable ? 1 : 0
            card.addSubview(closeIcon)
            
            // Close button
            let closeButton = UIButton(type: .custom)
            closeButton.translatesAutoresizingMaskIntoConstraints = false
            closeButton.backgroundColor = .clear
            closeButton.alpha = isDismissable ? 1 : 0
            closeButton.addAction(UIAction { [weak self] _ in
                self?.hideAlert()
                backOutButton?.action?()
            }, for: .touchUpInside)
            card.addSubview(closeButton)
            
            // Message, inside a scroll view for when it doesn't fit on screen.
            let messageScrollView = UIScrollView()
            messageScrollView.translatesAutoresizingMaskIntoConstraints = false
            messageScrollView.backgroundColor = .clear
            card.addSubview(messageScrollView)
            
            let messageLabel = UILabel()
            messageLabel.translatesAutoresizingMaskIntoConstraints = false
            messageLabel.numberOfLines = 0
            messageLabel.attributedText = message.attributed()
            messageScrollView.addSubview(messageLabel)
            
            // The scroll view takes the message's full height, unless that would push the card above the safe area.
            let messageFullHeight = messageScrollView.heightAnchor.constraint(equalTo: messageScrollView.contentLayoutGuide.heightAnchor)
            // It sits just below the label's compression resistance, so a tall message scrolls instead of being cut off.
            messageFullHeight.priority = .defaultHigh - 1
            
            // Check whether to stack buttons vertically or horizontally.
            let titlesFitSideBySide = buttons.allSatisfy { eachButton in eachButton.title.count < 16 }
            let stackButtonsVertically = buttons.count > 2 || (buttons.count == 2 && !titlesFitSideBySide)

            let buttonViews = buttons.enumerated().map { index, eachButton in
                self.makeAlertButton(title: eachButton.title, index: index) { [weak self] in
                    self?.hideAlert()
                    eachButton.action?()
                }
            }
            
            // Stacked buttons each keep their own height, so a wrapped title doesn't stretch the others.
            let buttonsStack = UIStackView(arrangedSubviews: stackButtonsVertically ? buttonViews.reversed() : buttonViews)
            buttonsStack.translatesAutoresizingMaskIntoConstraints = false
            buttonsStack.axis = stackButtonsVertically ? .vertical : .horizontal
            buttonsStack.distribution = stackButtonsVertically ? .fill : .fillEqually
            buttonsStack.spacing = 10
            buttonsStack.clipsToBounds = false
            card.addSubview(buttonsStack)
            
            NSLayoutConstraint.activate([
                closeIcon.centerYAnchor.constraint(equalTo: alertIcon.centerYAnchor),
                closeIcon.trailingAnchor.constraint(equalTo: card.trailingAnchor, constant: -20),
                closeIcon.heightAnchor.constraint(equalToConstant: 14),
                closeIcon.widthAnchor.constraint(equalToConstant: 14),
                
                closeButton.centerXAnchor.constraint(equalTo: closeIcon.centerXAnchor),
                closeButton.centerYAnchor.constraint(equalTo: closeIcon.centerYAnchor),
                closeButton.heightAnchor.constraint(equalToConstant: 40),
                closeButton.widthAnchor.constraint(equalToConstant: 40),
                
                messageScrollView.topAnchor.constraint(equalTo: alertIcon.bottomAnchor, constant: 25),
                messageScrollView.leadingAnchor.constraint(equalTo: card.leadingAnchor, constant: 20),
                messageScrollView.trailingAnchor.constraint(equalTo: card.trailingAnchor, constant: -20),
                messageFullHeight,
                
                messageLabel.topAnchor.constraint(equalTo: messageScrollView.contentLayoutGuide.topAnchor),
                messageLabel.bottomAnchor.constraint(equalTo: messageScrollView.contentLayoutGuide.bottomAnchor),
                messageLabel.leadingAnchor.constraint(equalTo: messageScrollView.contentLayoutGuide.leadingAnchor),
                messageLabel.trailingAnchor.constraint(equalTo: messageScrollView.contentLayoutGuide.trailingAnchor),
                messageLabel.widthAnchor.constraint(equalTo: messageScrollView.frameLayoutGuide.widthAnchor),
                
                buttonsStack.topAnchor.constraint(equalTo: messageScrollView.bottomAnchor, constant: 25),
                buttonsStack.leadingAnchor.constraint(equalTo: card.leadingAnchor, constant: 15),
                buttonsStack.trailingAnchor.constraint(equalTo: card.trailingAnchor, constant: -15),
                buttonsStack.bottomAnchor.constraint(equalTo: card.bottomAnchor, constant: -15),
                
                // A message too long for the screen scrolls instead of pushing the card off the top.
                card.topAnchor.constraint(greaterThanOrEqualTo: chrome.overlay.safeAreaLayoutGuide.topAnchor, constant: 10)
            ])
            
            self.slideIn(chrome, on: host) {
                // Show the scroll bar when part of the message is hidden.
                if messageScrollView.contentSize.height > messageScrollView.bounds.height {
                    messageScrollView.flashScrollIndicators()
                }
            }
        }
    }
    
    // Hides the alert on this controller's own view, whichever controller showed it.
    func hideAlertOnOwnView() {
        self.alertPresenter = nil
        self.hideAlert()
    }
    
    func hideAlert() {
        let host = self.alertPresenter ?? self
        DispatchQueue.main.async {
            guard let overlay = host.view.liveAlertOverlay else { return }
            overlay.stopObservingKeyboard()
            self.slideOut(overlay, from: host)
            (host as? CoreViewController)?.handleWaitingPushes()
        }
    }
    
    // MARK: - Confirmation sheet

    /// A card the customer has to act on before something proceeds: a block of text
    /// and one affirmative button whose title *is* the statement being agreed to.
    ///
    /// It differs from showAlert in the two ways that statement needs: the button
    /// title wraps instead of truncating at one line, and a long message scrolls
    /// instead of growing the card past the bottom of a small screen. There is no
    /// close cross — the only ways out are confirming and cancelling, so nothing
    /// can be read as a confirmation that the customer never gave.
    ///
    /// `id` names *which* sheet this is and goes on the card, exactly as it does in
    /// showAlert — the two buttons carry their own identifiers, but those say what a
    /// tap does, not what card is up.
    func showConfirmationSheet(presentingController:UIViewController? = nil, id:String? = nil, title:String, message:String, confirmTitle:String, cancelTitle:String, confirmIdentifier:String, cancelIdentifier:String, onConfirm:@escaping () -> Void, onCancel:(() -> Void)? = nil) {

        let host = presentingController ?? self.alertHost

        self.alertPresenter = host

        DispatchQueue.main.async {
            // Replace whatever alert is already on screen, as showAlert does.
            let live = host.view.liveAlertOverlay
            live?.stopObservingKeyboard()
            live?.discardCard()

            let chrome = self.makeAlertChrome(live ?? AlertOverlayView(), on: host, cardColor: Colors.getColor("yelloworblue2"))
            let card = chrome.card
            card.accessibilityIdentifier = id

            let alertIcon = self.addAlertHeader(to: card, title: title, trailingLimit: card)

            // Message, inside a scroll view.
            let messageScrollView = UIScrollView()
            messageScrollView.translatesAutoresizingMaskIntoConstraints = false
            messageScrollView.backgroundColor = .clear
            card.addSubview(messageScrollView)

            let messageLabel = UILabel()
            messageLabel.translatesAutoresizingMaskIntoConstraints = false
            messageLabel.numberOfLines = 0
            messageLabel.attributedText = message.attributed()
            messageScrollView.addSubview(messageLabel)

            let confirmButton = self.makeWrappingAlertButton(title: confirmTitle, identifier: confirmIdentifier) { [weak self] in
                self?.hideAlert()
                onConfirm()
            }
            let cancelButton = self.makeAlertButton(title: cancelTitle, index: 0) { [weak self] in
                self?.hideAlert()
                onCancel?()
            }
            cancelButton.accessibilityIdentifier = cancelIdentifier

            let buttonsStack = UIStackView(arrangedSubviews: [confirmButton, cancelButton])
            buttonsStack.translatesAutoresizingMaskIntoConstraints = false
            buttonsStack.axis = .vertical
            buttonsStack.distribution = .fill
            buttonsStack.spacing = 10
            buttonsStack.clipsToBounds = false
            card.addSubview(buttonsStack)

            // The scroll view hugs its text (999, so it yields to the cap) and stops
            // growing at just under half the screen, leaving the buttons room.
            let scrollViewFitsText = messageScrollView.heightAnchor.constraint(equalTo: messageScrollView.contentLayoutGuide.heightAnchor)
            scrollViewFitsText.priority = UILayoutPriority(999)

            NSLayoutConstraint.activate([
                messageScrollView.topAnchor.constraint(equalTo: alertIcon.bottomAnchor, constant: 25),
                messageScrollView.leadingAnchor.constraint(equalTo: card.leadingAnchor, constant: 40),
                messageScrollView.trailingAnchor.constraint(equalTo: card.trailingAnchor, constant: -40),
                messageScrollView.heightAnchor.constraint(lessThanOrEqualToConstant: host.view.bounds.height * 0.45),
                scrollViewFitsText,

                messageLabel.topAnchor.constraint(equalTo: messageScrollView.contentLayoutGuide.topAnchor),
                messageLabel.bottomAnchor.constraint(equalTo: messageScrollView.contentLayoutGuide.bottomAnchor),
                messageLabel.leadingAnchor.constraint(equalTo: messageScrollView.contentLayoutGuide.leadingAnchor),
                messageLabel.trailingAnchor.constraint(equalTo: messageScrollView.contentLayoutGuide.trailingAnchor),
                messageLabel.widthAnchor.constraint(equalTo: messageScrollView.frameLayoutGuide.widthAnchor),

                buttonsStack.topAnchor.constraint(equalTo: messageScrollView.bottomAnchor, constant: 25),
                buttonsStack.leadingAnchor.constraint(equalTo: card.leadingAnchor, constant: 15),
                buttonsStack.trailingAnchor.constraint(equalTo: card.trailingAnchor, constant: -15),
                buttonsStack.bottomAnchor.constraint(equalTo: card.bottomAnchor, constant: -15)
            ])

            self.slideIn(chrome, on: host)
        }
    }

    func showTextFieldAlert(presentingController: UIViewController? = nil, id: String? = nil, title: String, message: String = "", initialText: String, placeholder: String, keyboardType: UIKeyboardType = .default, cancelTitle: String, saveTitle: String, onSave: @escaping (String) -> Void) {
        
        let host = presentingController ?? self.alertHost
        
        self.alertPresenter = host
        
        DispatchQueue.main.async {
            let overlay = host.view.liveAlertOverlay ?? AlertOverlayView()
            overlay.stopObservingKeyboard()
            overlay.discardCard()
            let chrome = self.makeAlertChrome(overlay, on: host, cardColor: Colors.getColor("yelloworblue2"))
            let card = chrome.card
            card.accessibilityIdentifier = id

            let alertIcon = self.addAlertHeader(to: card, title: title, trailingLimit: card)
            
            // Add message, if present.
            let messageLabel: UILabel?
            if message.isEmpty {
                messageLabel = nil
            } else {
                let label = UILabel()
                label.translatesAutoresizingMaskIntoConstraints = false
                label.numberOfLines = 0
                label.attributedText = message.attributed()
                card.addSubview(label)
                messageLabel = label
            }
            
            // Text field container.
            let fieldView = UIView()
            fieldView.translatesAutoresizingMaskIntoConstraints = false
            fieldView.backgroundColor = .white
            fieldView.layer.cornerRadius = 8
            fieldView.clipsToBounds = true
            card.addSubview(fieldView)

            // Text field — Gilroy-Regular 16, black, 15pt side padding (as OTP).
            let textField = UITextField()
            textField.translatesAutoresizingMaskIntoConstraints = false
            textField.font = UIFont(name: "Gilroy-Regular", size: 16)
            textField.textColor = .black
            textField.text = initialText
            textField.placeholder = placeholder
            textField.textAlignment = .left
            textField.keyboardType = keyboardType
            textField.autocapitalizationType = (keyboardType == .default) ? .sentences : .none
            textField.returnKeyType = .done
            textField.accessibilityIdentifier = TestID.Alert.textField
            fieldView.addSubview(textField)
            
            // Dismissal helper.
            let dismiss: (@escaping () -> Void) -> Void = { [weak self] completion in
                if let tokens = overlay.keyboardObserverTokens {
                    tokens.forEach { NotificationCenter.default.removeObserver($0) }
                    overlay.keyboardObserverTokens = nil
                }
                // No keyboard up (e.g. it was dismissed via Done) — just exit.
                guard host.view.endEditing(true) else {
                    self?.hideAlert()
                    completion()
                    return
                }
                chrome.cardBottom.constant = -host.view.safeAreaInsets.bottom
                UIView.animate(withDuration: 0.25, delay: 0, options: .curveEaseInOut, animations: {
                    host.view.layoutIfNeeded()
                }) { _ in
                    self?.hideAlert()
                    completion()
                }
            }
            
            let cancelButton = self.makeAlertButton(title: cancelTitle, index: 0) { dismiss({}) }
            let saveButton = self.makeAlertButton(title: saveTitle, index: 1) {
                let enteredText = textField.text ?? ""
                dismiss({ onSave(enteredText) })
            }
            
            let buttonsStack = UIStackView(arrangedSubviews: [cancelButton, saveButton])
            buttonsStack.translatesAutoresizingMaskIntoConstraints = false
            buttonsStack.axis = .horizontal
            buttonsStack.distribution = .fillEqually
            buttonsStack.spacing = 10
            buttonsStack.clipsToBounds = false
            card.addSubview(buttonsStack)
            
            if let messageLabel {
                NSLayoutConstraint.activate([
                    messageLabel.topAnchor.constraint(equalTo: alertIcon.bottomAnchor, constant: 25),
                    messageLabel.leadingAnchor.constraint(equalTo: card.leadingAnchor, constant: 20),
                    messageLabel.trailingAnchor.constraint(equalTo: card.trailingAnchor, constant: -20)
                ])
            }
            
            NSLayoutConstraint.activate([
                fieldView.topAnchor.constraint(equalTo: (messageLabel ?? alertIcon).bottomAnchor, constant: 25),
                fieldView.leadingAnchor.constraint(equalTo: card.leadingAnchor, constant: 20),
                fieldView.trailingAnchor.constraint(equalTo: card.trailingAnchor, constant: -20),
                fieldView.heightAnchor.constraint(equalToConstant: 45),

                textField.leadingAnchor.constraint(equalTo: fieldView.leadingAnchor, constant: 15),
                textField.trailingAnchor.constraint(equalTo: fieldView.trailingAnchor, constant: -15),
                textField.centerYAnchor.constraint(equalTo: fieldView.centerYAnchor),

                buttonsStack.topAnchor.constraint(equalTo: fieldView.bottomAnchor, constant: 20),
                buttonsStack.leadingAnchor.constraint(equalTo: card.leadingAnchor, constant: 15),
                buttonsStack.trailingAnchor.constraint(equalTo: card.trailingAnchor, constant: -15),
                buttonsStack.bottomAnchor.constraint(equalTo: card.bottomAnchor, constant: -15)
            ])
            
            // Slide the card up.
            self.slideIn(chrome, on: host) {
                textField.becomeFirstResponder()
            }
            
            // Keyboard avoidance: lift the card so its bottom sits just above the
            // keyboard while editing, and drop it back when the keyboard hides.
            let notificationCenter = NotificationCenter.default
            var tokens: [NSObjectProtocol] = []
            tokens.append(notificationCenter.addObserver(forName: UIResponder.keyboardWillShowNotification, object: nil, queue: .main) { note in
                guard let keyboardFrame = (note.userInfo?[UIResponder.keyboardFrameEndUserInfoKey] as? NSValue)?.cgRectValue else { return }
                chrome.cardBottom.constant = -keyboardFrame.height - 10
                UIView.animate(withDuration: 0.25) { host.view.layoutIfNeeded() }
            })
            tokens.append(notificationCenter.addObserver(forName: UIResponder.keyboardWillHideNotification, object: nil, queue: .main) { _ in
                chrome.cardBottom.constant = -host.view.safeAreaInsets.bottom
                UIView.animate(withDuration: 0.25) { host.view.layoutIfNeeded() }
            })
            overlay.keyboardObserverTokens = tokens
        }
    }

    // MARK: - Loading overlay

    // Shows a non-dismissable loading overlay over this view controller.
    // `id` names which loading card this is (TestID.Loading.…) — see showAlert.
    func showLoading(id: String? = nil, message: String, ifStillHeld: Bool = false) {
        let isForCore = self is CoreViewController && Thread.isMainThread
        if isForCore { coreOverlaysArriving += 1 }
        DispatchQueue.main.async {
            if isForCore { coreOverlaysArriving -= 1 }
            
            // Never cover the PIN pad.
            if let coreVC = self as? CoreViewController, !coreVC.userHasSignedIn {
                coreVC.loadingMessageAfterSignIn = message
                return
            }
            
            // A held card whose request finished in the meantime stays gone.
            if ifStillHeld {
                guard let coreVC = self as? CoreViewController, coreVC.loadingMessageAfterSignIn != nil else { return }
                coreVC.loadingMessageAfterSignIn = nil
            }
            
            // Already showing → just swap the message, don't stack a second overlay.
            if let existing = self.view.subviews.compactMap({ $0 as? LoadingOverlayView }).first(where: { !$0.isDismissing }) {
                existing.messageLabel?.text = message
                // The message swap makes this a different card to the suite, so
                // the id has to move with it.
                existing.card?.accessibilityIdentifier = id
                return
            }

            // A plain view over everything absorbs all touches, so nothing
            // behind it is tappable and there's no gesture to dismiss it.
            let overlay = LoadingOverlayView()
            let chrome = self.makeAlertChrome(overlay, on: self, cardColor: Colors.getColor("whiteorblue3"))
            let card = chrome.card
            card.accessibilityIdentifier = id

            // Spinner
            let spinner = UIActivityIndicatorView(style: .medium)
            spinner.color = Colors.getColor("blackorwhite")
            spinner.startAnimating()
            
            // Message (bold, sitting to the right of the spinner).
            let label = UILabel()
            label.numberOfLines = 0
            label.textAlignment = .center
            label.font = UIFont(name: "Gilroy-Bold", size: 16)
            label.textColor = Colors.getColor("blackorwhite")
            label.text = message
            overlay.messageLabel = label
            
            // Lay the spinner and message out as a horizontal row centred in the
            // card. The row's top/bottom padding drives the card height.
            let row = UIStackView(arrangedSubviews: [spinner, label])
            row.translatesAutoresizingMaskIntoConstraints = false
            row.axis = .horizontal
            row.alignment = .center
            row.spacing = 11
            card.addSubview(row)
            
            NSLayoutConstraint.activate([
                row.topAnchor.constraint(equalTo: card.topAnchor, constant: 25),
                row.bottomAnchor.constraint(equalTo: card.bottomAnchor, constant: -25),
                row.centerXAnchor.constraint(equalTo: card.centerXAnchor),
                row.leadingAnchor.constraint(greaterThanOrEqualTo: card.leadingAnchor, constant: 25)
            ])
            
            self.slideIn(chrome, on: self)
        }
    }
    
    // Slides the loading overlay back down and removes it.
    func hideLoading() {
        DispatchQueue.main.async {
            (self as? CoreViewController)?.loadingMessageAfterSignIn = nil
            for overlay in self.view.subviews.compactMap({ $0 as? LoadingOverlayView }) where !overlay.isDismissing {
                self.slideOut(overlay, from: self)
            }
            (self as? CoreViewController)?.handleWaitingPushes()
        }
    }
}

extension CoreViewController {
    
    func showsNoAlertOrLoading() -> Bool {
        let loadingIsUp = self.view.subviews.contains { ($0 as? LoadingOverlayView)?.isDismissing == false }
        return coreOverlaysArriving == 0 && self.view.liveAlertOverlay == nil && !loadingIsUp
    }
    
    func syncingCardIsUp() -> Bool {
        return self.view.subviews.contains { overlay in
            guard let overlay = overlay as? LoadingOverlayView, !overlay.isDismissing else { return false }
            return overlay.messageLabel?.text == Language.getWord(withID: "syncingwallet3")
        }
    }
    
    // Slides the loading overlay down, and brings it back once the user has signed in.
    func holdLoadingUntilSignIn() {
        DispatchQueue.main.async {
            let subviews = self.view.subviews
            for overlay in subviews.compactMap({ $0 as? LoadingOverlayView }) where !overlay.isDismissing {
                // fromPinToHome shows the syncing card again.
                if let message = overlay.messageLabel?.text, message != Language.getWord(withID: "syncingwallet3") {
                    self.loadingMessageAfterSignIn = message
                }
                self.slideOut(overlay, from: self)
            }
        }
    }
    
    func bringBackHeldLoading() {
        if let message = self.loadingMessageAfterSignIn {
            self.showLoading(message: message, ifStillHeld: true)
        }
    }
}
