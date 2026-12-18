//
//  SendNFC.swift
//  bittr
//
//  Created by Tom Melters on 12/18/26.
//

import Foundation
import UIKit
import CoreNFC

extension SendViewController: NFCNDEFReaderSessionDelegate {
    
    func didTapNFC() {
        Log.info("Did tap NFC button.")
        
        // Make sure NFC scanning is available on this device.
        guard NFCNDEFReaderSession.readingAvailable else {
            Log.info("NFC not available on device.")
            self.showAlert(title: Language.getWord(withID: "nfcnotsupported"), message: Language.getWord(withID: "nfcnotavailable"), buttons: [.dismiss(Language.getWord(withID: "okay"))])
            return
        }
        
        let session = NFCNDEFReaderSession(delegate: self, queue: nil, invalidateAfterFirstRead: true)
        session.alertMessage = Language.getWord(withID: "sendvcnfcmessage")
        self.nfcSession = session
        self.coreVC?.isReadingNFCTag = true
        session.begin()
    }
    
    func readerSession(_ session: NFCNDEFReaderSession, didDetectNDEFs messages: [NFCNDEFMessage]) {
        let codes = messages.flatMap(\.records).compactMap { record -> String? in
            if let url = record.wellKnownTypeURIPayload() { return url.absoluteString }
            return record.wellKnownTypeTextPayload().0
        }
        DispatchQueue.main.async {
            guard let code = codes.first(where: { $0.parsedPaymentCode().isRecognized }) else {
                self.showAlert(title: Language.getWord(withID: "oops"), message: Language.getWord(withID: "nfcnocode"), buttons: [.dismiss(Language.getWord(withID: "okay"))])
                return
            }
            self.pasteCode(code)
        }
    }
    
    func readerSession(_ session: NFCNDEFReaderSession, didInvalidateWithError error: Error) {
        Log.info("NFC session ended: \(error.localizedDescription)")
        DispatchQueue.main.async {
            guard self.nfcSession === session else { return }
            self.nfcSession = nil
            self.coreVC?.nfcTagReadingEnded()
        }
    }
    
}
