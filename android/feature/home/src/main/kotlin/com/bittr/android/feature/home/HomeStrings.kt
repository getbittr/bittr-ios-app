package com.bittr.android.feature.home

/**
 * Home's copy, ported verbatim from `ios/bittr/Language.swift`.
 *
 * Same arrangement as `SignupStrings` and `UnlockStrings` — Kotlin constants until
 * the shared string extraction exists, with the iOS dictionary id named on each so
 * the extraction is mechanical rather than a re-translation.
 */
internal object HomeStrings {

    /** `yourwallet`. Lower case in the dictionary, and drawn that way. */
    const val YOUR_WALLET = "your wallet"

    // The action row.
    const val SEND = "Send"
    const val MOVE = "Move"
    const val RECEIVE = "Receive"
    const val BUY = "Buy"

    // The value and map cards under the balance card — `homevcvalue`, `homevcmap`.
    const val VALUE = "value"
    const val MAP = "map"

    /**
     * `notransactions1` + `buy` + `notransactions2`.
     *
     * iOS assembles this from three dictionary entries so the middle one can be bold
     * — it builds an HTML string and hands it to `NSAttributedString`. Kept as three
     * parts here for the same reason, and because the split is what the extraction
     * has to carry.
     */
    const val NO_TRANSACTIONS_1 = "There are no transactions. Tap "
    const val NO_TRANSACTIONS_2 = " to get your first bitcoin."

    // `syncingwallet` / `syncingwallet2` — the guard iOS puts in front of every
    // action that needs the node. See HomeScreen.
    const val SYNCING_WALLET = "Syncing wallet"
    const val SYNCING_WALLET_2 = "Please wait a moment while we're syncing your wallet."

    const val OKAY = "Okay"
    const val OOPS = "Oops!"
    const val CONVERSION_FAIL =
        "We're experiencing an issue fetching the latest conversion rates. Temporarily, our calculations - if " +
            "available - won't reflect bitcoin's current value."
    const val SYNC_FAIL =
        "We couldn't sync your wallet, so the balance and transactions shown may be outdated.\n\n" +
            "Pull down on the home screen to try again."
    const val CONVERSION_UNAVAILABLE = "Conversion rates unavailable"
    const val WALLET_SYNC_FAILED = "Wallet sync failed"

    // The transaction screen — `TransactionVCLanguage.swift`.
    /** `transaction`. */
    const val TRANSACTION = "transaction"
    const val AMOUNT = "Amount"
    const val TYPE = "Type"
    const val REGULAR = "Regular"
    const val INSTANT = "Instant"
    /** `feespaid`. */
    const val FEES_PAID = "Fees paid"
    const val CONFIRMATIONS = "Confirmations"
    const val UNCONFIRMED = "Unconfirmed"
    const val ID = "ID"
    /** `currentvalue`. */
    const val CURRENT_VALUE = "Current value"
    const val COPIED = "Copied"

    // The sync overlay — `SyncingStatus.swift`'s four rows.
    const val FETCH_CONVERSION_RATES = "Fetch conversion rates"
    const val START_LIGHTNING_NODE = "Start lightning node"
    const val SYNC_WALLET = "Sync wallet"
    const val FINAL_CALCULATIONS = "Final calculations"
    const val DESCRIPTION = "Description"

    // The bittr payout summary (`showConfetti`) and a bittr purchase's section — `TransactionVCLanguage.swift`.
    /** `goodjob`. */
    const val GOOD_JOB = "Good job, you've just added new satoshis to your bitcoin piggy bank!"
    /** `reminder` / `reminderbody`. */
    const val REMINDER = "Reminder"
    const val REMINDER_BODY =
        "The funds in your lightning connection exist only on this device. Don't delete this app before closing the connection."
    /** `receivedatbittr`. */
    const val RECEIVED_AT_BITTR = "Received at bittr"
    const val TRANSFER_FEE = "Transfer fee"
    const val BITTR_FEE = "Bittr fee"
    const val SURCHARGE = "Surcharge"
    /** `purchasevalue`. */
    const val PURCHASE_VALUE = "Purchase value"
    const val EXCHANGE_RATE = "Exchange rate"
    const val PROFIT = "Profit"
    /** `transferfee1` — the first payout, into a new lightning connection. */
    const val TRANSFER_FEE_1 =
        "This is the first payout into your new lightning connection. For the setup of the connection, bittr incurs a " +
            "one-time fee of <b>10 000 satoshis</b>.\n\nThis fee covers the mining fees for opening and closing the " +
            "connection, plus the reservation of funds on our side of the connection.\n\nFor any future payouts into " +
            "this connection, there will be no additional mining fees."
    /** `transferfee2`. */
    const val TRANSFER_FEE_2 =
        "You have paid the mining fees for opening and closing a lightning connection in advance. While you are connected, there will be no additional mining fees."
    /** `transferfee3`. */
    const val TRANSFER_FEE_3 =
        "This fee does not go to bittr, but directly to the bitcoin miners. Due to the decentralized nature of the bitcoin network, miners have to be incentivized (partially with transaction fees) to keep the network secure."
    /** `bittrfee1`. */
    const val BITTR_FEE_1 =
        "Bittr does not charge subscription fees or take a cut in your gains. We charge a fixed fee of <b>1.5%</b> on incoming funds."
    /** `surcharge1`. */
    const val SURCHARGE_1 = "Bittr charges a <b>€ 1,00 surcharge</b> for payments <b>below € 100,00</b>."

    // `checkInternetConnection()` — before a pull-to-refresh.
    /** `checkyourconnection` / `trytoconnect`. */
    const val CHECK_YOUR_CONNECTION = "Check your connection"
    const val TRY_TO_CONNECT = "You don't seem to be connected to the internet. Please try to connect."
    const val NOTE = "Note"
    /** `addanote` — the button, the alert's title and its placeholder. */
    const val ADD_A_NOTE = "Add a note"
    const val SAVE = "Save"
    const val CANCEL = "Cancel"
    /** `channelclosuretransaction`. */
    const val CHANNEL_CLOSURE_TRANSACTION =
        "These are the funds from your closed lightning connection, returning to your regular wallet."

    // The balance screen — `MoveVCLanguage.swift` and `MoveViewController`'s alerts.
    const val BALANCE = "balance"
    /** `walletsubtitle`. */
    const val WALLET_SUBTITLE = "These are the funds in your bittr wallet and lightning connection."
    /** `total`. Lower case in the dictionary. */
    const val TOTAL = "total"
    const val CLOSE = "Close"
    /** `lightningchannel` / `lightningchannels`. */
    const val LIGHTNING_CONNECTIONS = "lightning connections"
    /** `lightningexplanation1`. */
    const val LIGHTNING_EXPLANATION_1 =
        "To send and receive instant bitcoin payments, you need to have a <b>lightning connection</b>.\n\n" +
            "To open a connection with bittr, buy bitcoin worth <b>between 20 and 100 CHF/EUR</b>. " +
            "Check your wallet's Buy section or getbittr.com for all information."
    const val INSTANT_PAYMENTS = "Instant payments"
    /** `questionvc13`. */
    const val QUESTION_VC_13 =
        "Your bittr wallet consists of a <b>bitcoin wallet</b> (for regular payments) and a <b>bitcoin lightning " +
            "connection</b> (for instant payments).\n\n<b>You don't have a lightning connection.</b>\n\nTo open a " +
            "connection with bittr, buy bitcoin worth <b>between 20 and 100 CHF/EUR</b>. Check your wallet's Buy " +
            "section or getbittr.com for all information."
    const val CONNECTION_CLOSED = "Connection closed"
    const val PENDING_CLOSURE =
        "Your lightning connection was recently closed. These funds (<pendingfunds> satoshis) will be deposited into your regular wallet."
    const val VIEW_ACTIVE_CONNECTION = "View active connection"
    const val SWAP = "Swap"

    // The transaction screen's swap stack: `swapid`, `swapstatus`, `swapsucceeded`, `swappending`,
    // `swapfailed`, `onchainid`, `lightningid`, `refundid`, `expecting`.
    const val SWAP_ID = "Swap ID"
    const val SWAP_STATUS = "Swap status"
    const val SWAP_SUCCEEDED = "Complete"
    const val SWAP_PENDING = "Pending"
    const val SWAP_FAILED = "Failed and refunded"
    const val ONCHAIN_ID = "Onchain ID"
    const val LIGHTNING_ID = "Lightning ID"
    const val REFUND_ID = "Refund ID"
    const val EXPECTING = "Expecting"

    /** The Type row for a swap: `onchaintolightning`, `lightningtoonchain`. */
    const val ONCHAIN_TO_LIGHTNING = "Onchain to Lightning"
    const val LIGHTNING_TO_ONCHAIN = "Lightning to Onchain"

    /** What iOS shows for a swap whose Boltz id is not in the cache. */
    const val UNAVAILABLE = "Unavailable"

    /** Not iOS copy: swaps (`SwapViewController`) are not ported yet. */
    const val SWAP_NOT_ON_ANDROID = "Swapping between regular and instant isn't available on Android yet."
}
