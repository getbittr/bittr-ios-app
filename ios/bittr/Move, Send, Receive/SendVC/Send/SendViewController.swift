//
//  SendViewController.swift
//  bittr
//
//  Created by Tom Melters on 05/05/2023.
//

import UIKit
import LDKNode
import CoreNFC

class SendViewController: UIViewController, UITextFieldDelegate, UITextViewDelegate, OnchainSyncFailureReporting {
    
    // Generic
    @IBOutlet weak var yellowCard: UIView!
    @IBOutlet weak var scrollView: UIScrollView!
    @IBOutlet weak var scrollViewTrailing: NSLayoutConstraint!
    @IBOutlet weak var scrollViewBottom: NSLayoutConstraint!
    @IBOutlet weak var contentView: UIView!
    @IBOutlet weak var contentViewHeight: NSLayoutConstraint!
    @IBOutlet weak var contentViewBottom: NSLayoutConstraint!
    @IBOutlet weak var backgroundButton: UIButton!
    @IBOutlet weak var centerView: UIView!
    @IBOutlet weak var centerBackgroundButton: UIButton!
    
    // Switch view
    @IBOutlet weak var switchStack: UIView!
    @IBOutlet weak var viewRegular: UIView!
    @IBOutlet weak var viewInstant: UIView!
    @IBOutlet weak var regularButton: UIButton!
    @IBOutlet weak var instantButton: UIButton!
    @IBOutlet weak var labelRegular: UILabel!
    @IBOutlet weak var labelInstant: UILabel!
    @IBOutlet weak var iconLightning: UIImageView!
    @IBOutlet weak var switchQuestionMark: UIImageView!
    @IBOutlet weak var switchQuestionButton: UIButton!
    
    // To view
    @IBOutlet weak var addressStack: UIView!
    @IBOutlet weak var toView: UIView! // Background
    @IBOutlet weak var toTextField: SendToTextView!
    @IBOutlet weak var toTitle: UILabel!
    @IBOutlet weak var toButton: UIButton!
    @IBOutlet weak var backgroundQR: UIView!
    @IBOutlet weak var backgroundPaste: UIView!
    @IBOutlet weak var qrButton: UIButton!
    @IBOutlet weak var pasteButton: UIButton!
    @IBOutlet weak var stackLabelQR: UILabel!
    @IBOutlet weak var stackLabelPaste: UILabel!
    @IBOutlet weak var stackImageQR: UIImageView!
    @IBOutlet weak var stackImagePaste: UIImageView!
    @IBOutlet weak var backgroundNFC: UIView!
    @IBOutlet weak var nfcButton: UIButton!
    @IBOutlet weak var stackLabelNFC: UILabel!
    @IBOutlet weak var stackImageNFC: UIImageView!
    
    // Amount view
    @IBOutlet weak var amountStack: UIView!
    @IBOutlet var amountBelowAddress: NSLayoutConstraint!
    @IBOutlet weak var availableStack: UIView!
    @IBOutlet weak var btcView: UIView!
    @IBOutlet weak var btcLabel: UILabel!
    @IBOutlet weak var btcButton: UIButton!
    @IBOutlet weak var amountView: UIView! // Background
    @IBOutlet weak var amountTextField: UITextField!
    @IBOutlet weak var amountButton: UIButton!
    @IBOutlet weak var availableAmount: UILabel!
    @IBOutlet weak var questionCircle: UIImageView!
    @IBOutlet weak var availableButton: UIButton!
    @IBOutlet weak var availableQuestionButton: UIButton!
    @IBOutlet weak var bdkSpinner: UIActivityIndicatorView!
    
    // Main scroll - Next button
    @IBOutlet weak var nextView: UIView! // Background
    @IBOutlet var nextBelowAvailable: NSLayoutConstraint!
    @IBOutlet weak var nextSpinner: UIActivityIndicatorView!
    @IBOutlet weak var nextLabel: UILabel! // Next or Manual input
    @IBOutlet weak var nextButton: UIButton!
    @IBOutlet weak var arrowIconWidth: NSLayoutConstraint!
    @IBOutlet weak var arrowIconLeading: NSLayoutConstraint!
    @IBOutlet weak var arrowIcon: UIImageView!
    
    // Confirm view
    @IBOutlet weak var confirmContainer: UIView!
    
    // Variables
    var coreVC:CoreViewController?
    var homeVC:HomeViewController?
    var maximumSendableOnchainSats:Int?
    var didTapAvailable = false
    var filledInAmount:String? // The amount the app itself last put in the amount field.
    var completedTransaction:Transaction?
    var bitcoinQR = ""
    var bitcoinQRInvoice = ""
    var toTextIsTyped = false
    var pendingLightningInvoice = ""
    var pendingOnchainAddress = ""
    var pendingOnchainAmount:Int = 0
    var nfcSession: NFCNDEFReaderSession?
    
    // Pending URI data from segue
    var pendingPaymentURI: String?
    
    // Pending LNURL data
    var pendingLNURLSource: String? // The LNURL or lightning address the pending data belongs to.
    var pendingLNURLCallback: String?
    var pendingLNURLDescription: String?
    var pendingLNURLMetadata: String?
    var pendingLNURLMinAmount: Int?
    var pendingLNURLMaxAmount: Int?
    
    // LNURL Withdraw request properties
    var pendingWithdrawCallback: String?
    var pendingWithdrawK1: String?
    var pendingWithdrawMinAmount: Int?
    var pendingWithdrawMaxAmount: Int?
    
    // LNURL Pay request properties
    var pendingLnurlInvoice:String?
    var pendingLnurlNote:String?
    
    // LNURL Auth
    var pendingLnurlAuth: LNURLAuthRequest?
    
    // User selected variables
    var selectedCurrency:SelectedCurrency = .satoshis
    var onchainOrLightning:OnchainOrLightning = .lightning
    
    // Confirm variables
    var confirmSendVC:ConfirmSendViewController?
    var feeEstimates:FeeEstimates?
    
    // Row layout
    lazy var amountBelowSwitch = self.amountStack.topAnchor.constraint(equalTo: self.viewRegular.bottomAnchor, constant: 30)
    lazy var nextBelowAddress = self.nextView.topAnchor.constraint(equalTo: self.addressStack.bottomAnchor, constant: 20)
    
    override func viewDidLoad() {
        super.viewDidLoad()

        // Set colors and language
        self.changeColors()
        self.setWords()
        self.setBasicStyling()
        self.addHeader(iconLight: "iconpiggywhite", iconDark: "iconpiggyyellow", title: Language.getWord(withID: "sendbitcoin"))
        
        // Set default currency to satoshis
        self.btcLabel.text = "Sats"
        
        // Initialize UI and set Send All.
        self.updateLabels()
        
        // Handle pending URI data from segue.
        self.checkForPendingURI()
    }
    
    func setSendAllLabel() {
        guard self.isViewLoaded else { return }
        
        if self.onchainOrLightning == .onchain {
            // Set "Send all" for onchain transactions.
            
            if BitcoinManager.shared.bdkWallet == nil || !BitcoinManager.shared.bdkWalletHasBeenScanned || BitcoinManager.shared.bdkWalletIsScanning {
                Log.info("BDK wallet isn't available yet.")
                self.bdkWalletUnavailable()
            } else {
                Log.info("BDK wallet is available.")
                
                // Ensure current fee rates have been fetched.
                guard let feeEstimates else {
                    self.bdkSpinner.startAnimating()
                    Task { await self.fetchFeeEstimatesThenSetSendAllLabel() }
                    return
                }
                
                // Calculate maximum sendable onchain amount.
                // Minimum 0 satoshis. Minimum 1 sat/Vbyte.
                self.bdkSpinner.startAnimating()
                DispatchQueue.global(qos: .userInitiated).async {
                    let sendable = self.getMaximumSendableSats(satPerVb: feeEstimates.hour.wholeSatPerVb)
                        ?? max(BitcoinManager.shared.bittrWallet.satoshisOnchainSpendable ?? 0, 0)
                    
                    DispatchQueue.main.async {
                        self.bdkSpinner.stopAnimating()
                        self.maximumSendableOnchainSats = sendable
                        self.availableAmount.text = Language.getWord(withID:"youcansend").replacingOccurrences(of: "<amount>", with: "\(sendable)".addSpaces())
                    }
                }
            }
        } else {
            // Set "Send all" for lightning payments.
            self.bdkSpinner.stopAnimating()
            let lightningSats = (BitcoinManager.shared.bittrWallet.lightningChannels.getActiveChannel()?.outboundCapacityMsat ?? 0)/1000
            self.availableAmount.text = Language.getWord(withID:"youcansend").replacingOccurrences(of: "<amount>", with: "\(lightningSats)".addSpaces())
        }
    }
    
    func fetchFeeEstimatesThenSetSendAllLabel() async {
        Log.info("Will download fee estimates.")
        
        let feeEstimates = await BitcoinManager.shared.getFeeEstimates()
        
        await MainActor.run {
            self.bdkSpinner.stopAnimating()
            
            guard let feeEstimates else {
                Log.info("Could not fetch recommended fees; quoting the spendable balance instead.")
                let spendable = max(BitcoinManager.shared.bittrWallet.satoshisOnchainSpendable ?? 0, 0)
                self.availableAmount.text = Language.getWord(withID:"youcansend").replacingOccurrences(of: "<amount>", with: "\(spendable)".addSpaces())
                return
            }
            self.feeEstimates = feeEstimates
            
            self.setSendAllLabel()
        }
    }
    
    func bdkWalletUnavailable() {
        
        // Show alert.
        self.availableAmount.text = Language.getWord(withID:"youcansend").replacingOccurrences(of: "<amount>", with: "0")
        self.bdkSpinner.startAnimating()
        self.showAlert(title: Language.getWord(withID: "syncing"), message: Language.getWord(withID: "awaitingbdksync"), buttons: [.dismiss(Language.getWord(withID: "okay"))])
        
        // A previously scanned wallet waits for its light sync instead of scanning again.
        if BitcoinManager.shared.bdkWallet != nil, BitcoinManager.shared.hasStoredFullScan, BitcoinManager.shared.bdkLightSyncIsRunning {
            Log.info("Waiting for the loaded BDK wallet's light sync.")
        } else if !BitcoinManager.shared.bdkWalletIsScanning {
            Log.info("BDK wallet isn't scanning. Will start scan.")
            
            DispatchQueue.global(qos: .userInitiated).async {
                let didStartBDK = BitcoinManager.shared.didStartBDK()
                DispatchQueue.main.async {
                    if didStartBDK {
                        Log.info("Did start BDK.")

                        BitcoinManager.shared.didSyncBdkWallet { hasBeenSynced in
                            if hasBeenSynced {
                                Log.info("Did scan BDK wallet.")
                                self.setSendAllLabel()
                            } else {
                                Log.info("Could not scan BDK wallet.")
                                self.presentOnchainSyncFailedAlert()
                            }
                        }
                    } else {
                        Log.info("Could not start BDK.")
                        self.presentOnchainSyncFailedAlert()
                    }
                }
            }
        } else {
            Log.info("Waiting for BDK wallet to finish scanning.")
        }
    }
    
    @IBAction func amountButtonTapped(_ sender: UIButton) {
        if let invoiceAmount = self.invoiceAmount {
            self.showInvoiceAmountFixed(invoiceAmount)
            return
        }
        self.amountTextField.becomeFirstResponder()
        self.amountButton.alpha = 0
    }
    
    @IBAction func toButtonTapped(_ sender: UIButton) {
        self.toTextField.becomeFirstResponder()
        self.toButton.alpha = 0
    }
    
    @objc func doneButtonTapped() {
        // Only handle amount field since address field doesn't have a Done button
        if self.amountTextField.isFirstResponder {
            // Move to next step
            self.amountTextField.resignFirstResponder()
            self.nextButtonTapped(self.nextButton)
        }
    }
    
    func selectCurrency(_ type:SelectedCurrency) {
        switch type {
        case .bitcoin: self.btcLabel.text = "BTC"
        case .satoshis: self.btcLabel.text = "Sats"
        case .currency:
            guard self.hasCurrentConversionRate() else {
                self.showConversionRateUnavailable()
                return
            }
            let currency = CacheStore.value(for: CacheKeys.currency) ?? "EUR"
            self.btcLabel.text = currency
        }
        self.selectedCurrency = type
    }
    
    // A fiat amount is only converted with a rate fetched in this session.
    func hasCurrentConversionRate() -> Bool {
        self.homeVC?.didFetchConversion == true && BitcoinManager.shared.bittrWallet.getCorrectBitcoinValue().currentValue > 0
    }
    
    func showConversionRateUnavailable() {
        self.showAlert(title: Language.getWord(withID: "oops"), message: Language.getWord(withID: "conversionfailsend"), buttons: [.dismiss(Language.getWord(withID: "okay"))])
    }
    
    @IBAction func availableButtonTapped(_ sender: UIButton) {
        if let invoiceAmount = self.invoiceAmount {
            self.showInvoiceAmountFixed(invoiceAmount)
            return
        }
        self.selectCurrency(.satoshis)
        
        if self.onchainOrLightning == .onchain {
            // Regular - use satoshis for onchain too
            let sendableInSatoshis:Int = self.maximumSendableOnchainSats ?? max(BitcoinManager.shared.bittrWallet.satoshisOnchainSpendable ?? 0, 0)
            self.fillInAmount("\(sendableInSatoshis)")
            self.didTapAvailable = true
        } else {
            // Instant
            let sendableInSatoshis:Int = Int((BitcoinManager.shared.bittrWallet.lightningChannels.getActiveChannel()?.outboundCapacityMsat ?? 0)/1000)
            self.fillInAmount("\(sendableInSatoshis)")
        }
    }
    
    func fillInAmount(_ amount:String) {
        self.amountTextField.text = amount
        self.filledInAmount = amount
        self.didTapAvailable = false
    }
    
    // An invoice that carries an amount is paid for exactly that amount.
    var invoiceAmount: Int? {
        guard self.onchainOrLightning == .lightning, let amountMsat = (self.toTextField.text ?? "").trimmingCharacters(in: .whitespacesAndNewlines).bolt11Invoice()?.amountMilliSatoshis() else { return nil }
        return Int(amountMsat)/1000
    }
    
    func updateAmountLock() {
        let invoiceAmount = self.invoiceAmount
        if let invoiceAmount {
            if self.amountTextField.isFirstResponder { self.amountTextField.resignFirstResponder() }
            if self.amountTextField.text != "\(invoiceAmount)" || self.selectedCurrency != .satoshis {
                self.fillInAmount("\(invoiceAmount)")
                self.btcLabel.text = "Sats"
                self.selectedCurrency = .satoshis
            }
        }
        self.amountView.alpha = invoiceAmount == nil ? 1 : 0.6
        self.btcView.alpha = invoiceAmount == nil ? 1 : 0.6
    }
    
    func showInvoiceAmountFixed(_ invoiceAmount:Int) {
        self.view.endEditing(true)
        self.showAlert(title: Language.getWord(withID: "invoice"), message: Language.getWord(withID: "invoiceamountfixed").replacingOccurrences(of: "<amount>", with: "\(invoiceAmount)".addSpaces()), buttons: [.dismiss(Language.getWord(withID: "okay"))])
    }
    
    @IBAction func toPasteButtonTapped(_ sender: UIButton) {
        guard let pastedString = UIPasteboard.general.string else {
            self.view.endEditing(true)
            return
        }
        self.pasteCode(pastedString)
    }
    
    func pasteCode(_ code: String) {
        self.view.endEditing(true)
        self.handleScannedOrPastedString(code)
    }
    
    @IBAction func nfcButtonTapped(_ sender: UIButton) {
        self.view.endEditing(true)
        self.didTapNFC()
    }
    
    @IBAction func qrButtonTapped(_ sender: UIButton) {
        self.view.endEditing(true)
        self.performSegue(withIdentifier: "SendToScanner", sender: self)
    }
    
    @IBAction func backgroundButtonTapped(_ sender: UIButton) {
        self.view.endEditing(true)
    }
    
    @IBAction func nextButtonTapped(_ sender: UIButton) {
        self.view.endEditing(true)
        
        // The rates can fail to refresh after a fiat amount was entered.
        let enteredAmount = (self.amountTextField.text ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        if self.selectedCurrency == .currency, !enteredAmount.isEmpty, !self.hasCurrentConversionRate() {
            self.showConversionRateUnavailable()
            return
        }
        
        // Pending LNURL data only belongs to the LNURL it came from.
        let enteredCode = (self.toTextField.text ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        if self.pendingLNURLSource != (enteredCode.lud17URL() != nil ? enteredCode : enteredCode.lowercased()) {
            self.clearPendingLnurlState()
        }
        
        // Check if we have pending LNURL data FIRST (for when Next button shows "Done")
        if self.pendingLNURLCallback != nil, self.pendingLNURLMinAmount != nil, self.pendingLNURLMaxAmount != nil {
            self.handleLNURLAmountCompletion()
            return
        }
        
        // Check if we have pending withdraw request data
        if self.pendingWithdrawCallback != nil, self.pendingWithdrawMinAmount != nil, self.pendingWithdrawMaxAmount != nil {
            self.handleWithdrawAmountCompletion()
            return
        }
        
        if self.onchainOrLightning == .onchain {
            if BitcoinManager.shared.bdkWallet == nil || !BitcoinManager.shared.bdkWalletHasBeenScanned || BitcoinManager.shared.bdkWalletIsScanning {
                Log.info("BDK wallet isn't available yet.")
                self.bdkWalletUnavailable()
            } else {
                // Check onchain transaction.
                self.checkSendOnchain()
            }
        } else {
            // Check lightning transaction.
            self.checkSendLightning()
        }
    }
    
    override func prepare(for segue: UIStoryboardSegue, sender: Any?) {
        
        // Show new transaction in TransactionVC.
        if segue.identifier == "SendToTransaction" {
            if let transactionVC = segue.destination as? TransactionViewController {
                if let actualCompletedTransaction = self.completedTransaction {
                    transactionVC.tappedTransaction = actualCompletedTransaction
                    transactionVC.coreVC = self.coreVC
                }
            }
        } else if segue.identifier == "SendToSwap" {
            if let swapVC = segue.destination as? SwapViewController {
                swapVC.isFromOnchainPayment = true
                swapVC.pendingOnchainAmount = self.pendingOnchainAmount
                swapVC.pendingOnchainAddress = self.pendingOnchainAddress
                swapVC.coreVC = self.coreVC
                self.coreVC?.swapVC = swapVC
                
                // Clear pending data.
                self.pendingOnchainAddress = ""
                self.pendingOnchainAmount = 0
            }
        } else if segue.identifier == "SendToScanner" {
            if let scannerVC = segue.destination as? ScannerViewController {
                scannerVC.sendVC = self
            }
        }
    }
    
    
    @IBAction func switchTapped(_ sender: UIButton) {
        let tapped: OnchainOrLightning = (sender.boundString ?? "") == "onchain" ? .onchain : .lightning
        guard tapped != self.onchainOrLightning else { return }
        
        self.clearPendingLnurlState()
        self.didTapAvailable = false
        
        // Switch view.
        self.onchainOrLightning = tapped
        
        // The switch only shows for a combined QR, so both of its codes are at hand.
        UIView.animate(withDuration: 0.25) {
            self.toTextField.text = tapped == .onchain ? self.bitcoinQR : self.bitcoinQRInvoice
        }
        self.updateLabels()
    }
    
    @IBAction func btcButtonTapped(_ sender: UIButton) {
        self.view.endEditing(true)
        if let invoiceAmount = self.invoiceAmount {
            self.showInvoiceAmountFixed(invoiceAmount)
            return
        }
        
        let bitcoinValue = BitcoinManager.shared.bittrWallet.getCorrectBitcoinValue()
        self.showAlert(title: Language.getWord(withID: "selectcurrency"), message: Language.getWord(withID: "selectcurrencymessage"), buttons: [.dismiss(Language.getWord(withID: "cancel")), .action("Bitcoin") { self.selectCurrency(.bitcoin) }, .action("Satoshis") { self.selectCurrency(.satoshis) }, .action(bitcoinValue.chosenCurrency) { self.selectCurrency(.currency) }])
    }
    
    @IBAction func availableQuestionTapped(_ sender: UIButton) {
        self.view.endEditing(true)
        Log.info("Did tap available balance question mark.")
        
        if self.onchainOrLightning == .lightning {
            // User is sending Lightning.
            
            if BitcoinManager.shared.bittrWallet.lightningChannels.getActiveChannel() != nil {
                // User has an active lightning connection.
                self.coreVC!.launchQuestion(question: Language.getWord(withID: "limitlightning"), answer: Language.getWord(withID: "limitlightninganswer"), type: "lightningsendable")
            } else {
                // There's no active lightning connection.
                self.showAlert(title: Language.getWord(withID: "sendbitcoin"), message: Language.getWord(withID: "questionvc13"), buttons: [.dismiss(Language.getWord(withID: "okay"))])
            }
        } else {
            // User is sending on-chain.
            self.showAlert(title: Language.getWord(withID: "sendbitcoin"), message: Language.getWord(withID: "maximumonchain"), buttons: [.dismiss(Language.getWord(withID: "okay"))])
        }
    }
    
    @IBAction func switchQuestionTapped(_ sender: UIButton) {
        self.view.endEditing(true)
        
        self.showAlert(title: Language.getWord(withID: "transactiontype"), message: Language.getWord(withID: "transactiontype3"), buttons: [.dismiss(Language.getWord(withID: "okay"))])
    }
    
}

enum OnchainOrLightning {
    case onchain
    case lightning
}

enum SelectedCurrency {
    case bitcoin
    case satoshis
    case currency
}
