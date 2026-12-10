//
//  NotificationManager.swift
//  bittr
//
//  Created by Tom Melters on 1/28/26.
//

import UserNotifications
import UIKit


// MARK: Handling
extension AppDelegate {
    // Takes the already-parsed notification so each entry point parses userInfo
    // once. Driving the swap Live Activity is left to the callers: the foreground
    // paths fire-and-forget, while the background push handler awaits the update so
    // it doesn't end its background slot before the state lands.
    func handleNotification(_ thisNotification: BittrNotification, id:String?, title:String?, body:String?) {

        thisNotification.id = id
        thisNotification.title = title
        thisNotification.body = body

        if CacheManager.storeWaitingPush(thisNotification) {
            Log.info("Did store new notification of type \(thisNotification.type).")
        } else {
            Log.info("Notification has already been received.")
        }
        
        // Also for a repeat, which brings back a payout whose alert has gone.
        DispatchQueue.main.asyncAfter(deadline: .now() + 1) {
            thisNotification.handle()
        }
    }
}

extension BittrNotification {
    func handle() {
        NotificationCenter.default.post(NSNotification(name: NSNotification.Name(rawValue: "newNotification"), object: nil, userInfo: nil) as Notification)
    }
}

extension CoreViewController {
    @objc func newNotification() {
        self.handleWaitingPushes()
    }
    
    // Oldest first. A payout, swap or Lightning address push waits until the one before it is done.
    func handleWaitingPushes() {
        guard !self.walletIsBeingRemoved, !self.resettingPin, !self.removingWalletForIncorrectPin, !CacheManager.walletRemovalIsInProgress() else { return }
        
        // A held push whose alert has gone is shown again.
        if let heldPush = self.lightningNotification, self.userHasSignedIn, !self.isHandlingPayout, self.showsNoAlertOrLoading() {
            self.handlePush(heldPush)
        }
        
        for push in CacheManager.waitingPushes() where push.id != self.lightningNotification?.id {
            if push.type == .htlcIncoming, self.incomingPaymentIsWaiting { continue }
            if push.waitsForPushBeforeIt {
                guard self.lightningNotification == nil, !self.isHandlingPayout, !self.userHasSignedIn || self.showsNoAlertOrLoading() else { continue }
            }
            self.handlePush(push)
        }
    }
    
    func handlePush(_ push: BittrNotification) {
        switch push.type {
        case .lightningPayout:
            self.handlePayoutNotification(push)
        case .information:
            self.handleBittrNotification(push)
        case .swap:
            if let swapVC = self.homeVC?.moveVC?.swapVC {
                swapVC.handleSwapNotification(push)
            } else {
                self.handleSwapNotificationFromBackground(push)
            }
        case .lnUrl:
            self.handleLightningAddressNotification(push)
        case .htlcIncoming:
            // Bittr no longer holds the payment by then.
            guard Date().timeIntervalSince(push.date ?? Date()) < 3600 else { break }
            self.handleHTLCNotification()
        case .htlcExpired:
            self.handleHTLCExpiredNotification(push)
        case .unknown:
            self.handleBittrNotification(push)
        }
        
        // A push still waiting for the PIN, the sync or the user stays stored.
        let isWaiting = self.lightningNotification?.id == push.id || (push.type == .htlcIncoming && self.incomingPaymentIsWaiting)
        if !isWaiting, let pushId = push.id {
            CacheManager.didHandlePush(pushId)
        }
    }
}


// MARK: Object
class BittrNotification: NSObject {
    
    // General
    var id:String?
    var date:Date?
    var type:BittrNotificationType = .unknown
    var title:String?
    var body:String?
    
    // Lightning payout
    var notificationID:String?
    var amountMsat:Int? // lightningPayout and lnUrl item.
    
    // Information
    var headerText:String?
    var bodyText:String?
    
    // Swap
    var swapID:String?
    var status:String?
    
    // LNURL
    var metadata:String?
    var timeSent:String?
    var username:String?
    var endpoint:String?
}

enum BittrNotificationType {
    case lightningPayout
    case information
    case swap
    case lnUrl
    case htlcIncoming
    case htlcExpired
    case unknown
}


extension BittrNotification {
    
    // Pushes with the same key are the same push.
    var key: String {
        switch self.type {
        case .lightningPayout: return "payout:\(self.notificationID ?? "")"
        case .information: return "information:\(self.headerText ?? ""):\(self.bodyText ?? "")"
        case .swap: return "swap:\(self.swapID ?? ""):\(self.status ?? "")"
        case .lnUrl: return "lnurl:\(self.username ?? ""):\(self.timeSent ?? "")"
        case .htlcIncoming: return "htlcincoming:\(self.id ?? "")"
        case .htlcExpired: return "htlcexpired:\(self.timeSent ?? "")"
        case .unknown: return "unknown:\(self.title ?? ""):\(self.body ?? "")"
        }
    }
    
    // Opened from its banner or confirmed on the Device screen, so it needs no alert in the app. Kept for this session only.
    var wasNotified: Bool {
        get { BittrNotification.notifiedKeys.contains(self.key) }
        set { if newValue { BittrNotification.notifiedKeys.insert(self.key) } else { BittrNotification.notifiedKeys.remove(self.key) } }
    }
    private static var notifiedKeys = Set<String>()
    
    // These share lightningNotification, so only one is handled at a time.
    var waitsForPushBeforeIt: Bool {
        return self.type == .lightningPayout || self.type == .swap || self.type == .lnUrl
    }
}


// MARK: Caching
extension CacheManager {
    
    // When each push key last arrived. A push can come in through more than one entry point.
    private static var pushArrivals = [String: Date]()
    
    // Stores a push until it has been acted on. Returns false for a push already received.
    @discardableResult
    static func storeWaitingPush(_ push: BittrNotification, confirmedByUser: Bool = false) -> Bool {
        let waiting = self.waitingPushes()
        if let pushId = push.id {
            let seenIDs = CacheStore.value(for: CacheKeys.seenPushIDs) ?? []
            guard !seenIDs.contains(pushId) else { return false }
            CacheStore.set(Array((seenIDs + [pushId]).suffix(100)), for: CacheKeys.seenPushIDs)
        }
        if !confirmedByUser, let arrival = self.pushArrivals[push.key], Date().timeIntervalSince(arrival) < 10 { return false }
        if waiting.contains(where: { $0.key == push.key }) { return false }
        
        self.pushArrivals[push.key] = Date()
        self.storeWaitingPushes(waiting + [push])
        return true
    }
    
    static func waitingPushes() -> [BittrNotification] {
        var stored = CacheStore.plistObject(for: CacheKeys.waitingPushes) as? [NSDictionary] ?? []
        
        // Moves a push stored under the legacy single-push key.
        if let legacy = UserDefaults.standard.value(forKey: "latestNotification") as? NSDictionary {
            UserDefaults.standard.removeObject(forKey: "latestNotification")
            if legacy["hasBeenHandled"] as? Bool == false {
                stored.append(legacy)
                CacheStore.setPlistObject(stored, for: CacheKeys.waitingPushes)
            }
        }
        
        return stored.map { $0.toNotification() }
    }
    
    static func didHandlePush(_ pushId: String) {
        self.keepWaitingPushes { $0.id != pushId }
    }
    
    static func didHandlePayoutPushes(_ notificationId: String) {
        self.keepWaitingPushes { !($0.type == .lightningPayout && $0.notificationID == notificationId) }
    }
    
    static func didHandleIncomingPaymentPushes(arrivedBefore date: Date) {
        self.keepWaitingPushes { $0.type != .htlcIncoming || ($0.date ?? date) >= date }
    }
    
    private static func keepWaitingPushes(where shouldKeep: (BittrNotification) -> Bool) {
        let waiting = self.waitingPushes()
        let kept = waiting.filter(shouldKeep)
        guard kept.count != waiting.count else { return }
        self.storeWaitingPushes(kept)
    }
    
    private static func storeWaitingPushes(_ pushes: [BittrNotification]) {
        CacheStore.setPlistObject(pushes.map { $0.toDictionary() }, for: CacheKeys.waitingPushes)
    }
}


// MARK: Receiving
extension AppDelegate {
    
    // Notification came in while the app was closed.
    func userNotificationCenter(_ center: UNUserNotificationCenter, didReceive response: UNNotificationResponse, withCompletionHandler completionHandler: @escaping () -> Void) {
        Log.info("Did receive notification while app was closed.")
        
        let request = response.notification.request
        let thisNotification = request.content.userInfo.toNotification()
        thisNotification.wasNotified = true
        if thisNotification.type == .swap, let boltzID = thisNotification.swapID, let status = thisNotification.status {
            SwapLiveActivityController.update(boltzID: boltzID, boltzStatus: status)
        }
        self.handleNotification(thisNotification, id: request.identifier, title: request.content.title, body: request.content.body)
    }
    
    // Notification comes in while the app is in the foreground.
    func userNotificationCenter(_ center: UNUserNotificationCenter, willPresent notification: UNNotification, withCompletionHandler completionHandler: @escaping (UNNotificationPresentationOptions) -> Void) {
        Log.info("Did receive notification while app was open.")
        
        let request = notification.request
        let thisNotification = request.content.userInfo.toNotification()
        if thisNotification.type == .swap, let boltzID = thisNotification.swapID, let status = thisNotification.status {
            SwapLiveActivityController.update(boltzID: boltzID, boltzStatus: status)
        }
        self.handleNotification(thisNotification, id: request.identifier, title: request.content.title, body: request.content.body)

        if thisNotification.type == .swap {
            // Don't show banner while swap Live Activity is present anyway.
            completionHandler([])
            return
        }

        completionHandler([.banner, .list])
    }
    
    func application(_ application: UIApplication, didReceiveRemoteNotification userInfo: [AnyHashable : Any], fetchCompletionHandler completionHandler: @escaping (UIBackgroundFetchResult) -> Void) {
        Log.info("Did receive notification while app was closed. 2")
        
        let thisNotification = userInfo.toNotification()
        self.handleNotification(thisNotification, id: UUID().uuidString, title: nil, body: nil)

        if thisNotification.type == .swap, let boltzID = thisNotification.swapID, let status = thisNotification.status {
            // Await the Live Activity's local update so we don't end the background
            // slot before it lands — instead of guessing a fixed delay.
            Task {
                await SwapLiveActivityController.applyUpdate(boltzID: boltzID, boltzStatus: status)
                completionHandler(.newData)
            }
        } else {
            completionHandler(.newData)
        }
    }
}


// MARK: Parsing
extension BittrNotification {
    func toDictionary() -> NSDictionary {
        
        let thisDictionary = NSMutableDictionary()
        
        if self.id != nil {
            thisDictionary.setValue(self.id!, forKey: "id")
        }
        
        if self.date != nil {
            thisDictionary.setValue(Int(self.date!.timeIntervalSince1970), forKey: "date")
        }
        
        if self.title != nil {
            thisDictionary.setValue(self.title!, forKey: "title")
        }
        
        if self.body != nil {
            thisDictionary.setValue(self.body!, forKey: "body")
        }
        
        switch self.type {
        case .lightningPayout:
            thisDictionary.setValue("lightningPayout", forKey: "type")
            if self.notificationID != nil {
                thisDictionary.setValue(self.notificationID!, forKey: "notificationID")
            }
            if self.amountMsat != nil {
                thisDictionary.setValue(self.amountMsat!, forKey: "amountMsat")
            }
        case .information:
            thisDictionary.setValue("information", forKey: "type")
            if self.headerText != nil {
                thisDictionary.setValue(self.headerText!, forKey: "headerText")
            }
            if self.bodyText != nil {
                thisDictionary.setValue(self.bodyText!, forKey: "bodyText")
            }
        case .swap:
            thisDictionary.setValue("swap", forKey: "type")
            if self.swapID != nil {
                thisDictionary.setValue(self.swapID!, forKey: "swapID")
            }
            if self.status != nil {
                thisDictionary.setValue(self.status!, forKey: "status")
            }
        case .htlcIncoming:
            thisDictionary.setValue("htlcIncoming", forKey: "type")
        case .htlcExpired:
            thisDictionary.setValue("htlcExpired", forKey: "type")
            if self.headerText != nil {
                thisDictionary.setValue(self.headerText!, forKey: "headerText")
            }
            if self.bodyText != nil {
                thisDictionary.setValue(self.bodyText!, forKey: "bodyText")
            }
            if self.timeSent != nil {
                thisDictionary.setValue(self.timeSent!, forKey: "timeSent")
            }
        case .lnUrl:
            thisDictionary.setValue("lnUrl", forKey: "type")
            if self.amountMsat != nil {
                thisDictionary.setValue(self.amountMsat!, forKey: "amountMsat")
            }
            if self.metadata != nil {
                thisDictionary.setValue(self.metadata!, forKey: "metadata")
            }
            if self.timeSent != nil {
                thisDictionary.setValue(self.timeSent!, forKey: "timeSent")
            }
            if self.username != nil {
                thisDictionary.setValue(self.username!, forKey: "username")
            }
            if self.endpoint != nil {
                thisDictionary.setValue(self.endpoint!, forKey: "endpoint")
            }
        case .unknown:
            thisDictionary.setValue("unknown", forKey: "type")
        }
        
        return thisDictionary
    }
}

extension [AnyHashable:Any] {
    func toNotification() -> BittrNotification {
        
        let thisNotification = BittrNotification()
        thisNotification.date = Date()
        
        if let notificationData = self["bittr_specific_data"] as? [String: Any] {
            
            // Bittr Lightning payout.
            thisNotification.type = .lightningPayout
            
            // Get notification ID.
            if let notificationID = notificationData["notification_id"] as? String {
                thisNotification.notificationID = notificationID
            }
            
            // Get bitcoin amount.
            if let bitcoinAmountString = notificationData["bitcoin_amount"] as? String {
                thisNotification.amountMsat = bitcoinAmountString.toNumber().inSatoshis() * 1000
            }
            
        } else if let notificationData = self["bittr_notification"] as? [String: Any] {
            
            // General Bittr information.
            thisNotification.type = .information
            
            // Get header text.
            thisNotification.headerText = notificationData["header_text"] as? String ?? "oops"
            
            // Get body text.
            thisNotification.bodyText = notificationData["body_text"] as? String ?? Language.getWord(withID: "bittrnotificationfail")
            
        } else if let notificationData = self["swap_notification"] as? [String: Any] {
            
            // Swap notification.
            thisNotification.type = .swap
            
            // Get Swap ID.
            if let swapID = notificationData["swap_id"] as? String {
                thisNotification.swapID = swapID
            }
            
            if let status = notificationData["status"] as? String {
                thisNotification.status = status
            }
            
        } else if let notificationData = self["htlc_notification"] as? [String: Any] {
            if notificationData["expired"] as? Bool == true {
                thisNotification.type = .htlcExpired
                thisNotification.headerText = notificationData["header_text"] as? String
                thisNotification.bodyText = notificationData["body_text"] as? String
                thisNotification.timeSent = notificationData["time_sent"] as? String
            } else {
                thisNotification.type = .htlcIncoming
            }
        } else if self["htlc_notification"] != nil {
            thisNotification.type = .htlcIncoming
        } else if let notificationData = self["lightning_address_notification"] as? [String: Any] {
            
            // LNURL request.
            thisNotification.type = .lnUrl
            
            // Get amount Msat.
            if let amountMsat = notificationData["amount_msats"] as? Int {
                thisNotification.amountMsat = amountMsat
            }
            
            if let metadata = notificationData["metadata"] as? String {
                thisNotification.metadata = metadata
            }
            
            if let timeSent = notificationData["time_sent"] as? String {
                thisNotification.timeSent = timeSent
            }
            
            if let username = notificationData["username"] as? String {
                thisNotification.username = username
            }
            
            if let endpoint = notificationData["endpoint"] as? String {
                thisNotification.endpoint = endpoint
            }
            
        } else {
            
            // Unknown notification type.
            thisNotification.type = .unknown
            
        }
        
        return thisNotification
    }
}

extension NSDictionary {
    func toNotification() -> BittrNotification {
        
        let thisNotification = BittrNotification()
        
        if let id = self["id"] as? String {
            thisNotification.id = id
        }
        
        if let date = self["date"] as? Int {
            thisNotification.date = Date(timeIntervalSince1970: Double(date))
        }
        
        if let title = self["title"] as? String {
            thisNotification.title = title
        }
        
        if let body = self["body"] as? String {
            thisNotification.body = body
        }
        
        if let type = self["type"] as? String {
            switch type {
            case "lightningPayout": thisNotification.type = .lightningPayout
            case "information": thisNotification.type = .information
            case "swap": thisNotification.type = .swap
            case "lnUrl": thisNotification.type = .lnUrl
            case "htlcIncoming": thisNotification.type = .htlcIncoming
            case "htlcExpired": thisNotification.type = .htlcExpired
            default: thisNotification.type = .unknown
            }
        } else {
            thisNotification.type = .unknown
        }
        
        switch thisNotification.type {
        case .lightningPayout:
            if let notificationID = self["notificationID"] as? String {
                thisNotification.notificationID = notificationID
            }
            if let amountMsat = self["amountMsat"] as? Int {
                thisNotification.amountMsat = amountMsat
            }
        case .information:
            if let headerText = self["headerText"] as? String {
                thisNotification.headerText = headerText
            }
            if let bodyText = self["bodyText"] as? String {
                thisNotification.bodyText = bodyText
            }
        case .swap:
            if let swapID = self["swapID"] as? String {
                thisNotification.swapID = swapID
            }
            if let status = self["status"] as? String {
                thisNotification.status = status
            }
        case .htlcExpired:
            if let headerText = self["headerText"] as? String {
                thisNotification.headerText = headerText
            }
            if let bodyText = self["bodyText"] as? String {
                thisNotification.bodyText = bodyText
            }
            if let timeSent = self["timeSent"] as? String {
                thisNotification.timeSent = timeSent
            }
        case .lnUrl:
            if let amountMsat = self["amountMsat"] as? Int {
                thisNotification.amountMsat = amountMsat
            }
            if let metadata = self["metadata"] as? String {
                thisNotification.metadata = metadata
            }
            if let timeSent = self["timeSent"] as? String {
                thisNotification.timeSent = timeSent
            }
            if let username = self["username"] as? String {
                thisNotification.username = username
            }
            if let endpoint = self["endpoint"] as? String {
                thisNotification.endpoint = endpoint
            }
        case .htlcIncoming, .unknown:
            break
        }
        
        return thisNotification
    }
}
