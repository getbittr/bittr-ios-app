//
//  BittrWidget.swift
//  BittrWidget
//
//  Created by Tom Melters on 17/12/2024.
//

import WidgetKit
import SwiftUI

struct Provider: AppIntentTimelineProvider {
    
    func placeholder(in context: Context) -> SimpleEntry {
        SimpleEntry(date: Date(), configuration: ConfigurationAppIntent(), eurValue: "N/A", chfValue: "N/A", currency: "€", weekPrices: [], lightningAddress: nil)
    }

    func snapshot(for configuration: ConfigurationAppIntent, in context: Context) async -> SimpleEntry {
        SimpleEntry(date: Date(), configuration: configuration, eurValue: "94.250", chfValue: "94.250", currency: "€", weekPrices: sampleWeekPrices, lightningAddress: nil)
    }
    
    func timeline(for configuration: ConfigurationAppIntent, in context: Context) async -> Timeline<SimpleEntry> {
        
        let currentDate = Date()
        
        // A cache without a readable timestamp counts as stale.
        let mostRecentDownload = UserDefaults.standard.value(forKey: "mostrecentwidgetdata") as? NSDictionary
        let cachedAt = (mostRecentDownload?["timestamp"] as? Double).map { Date(timeIntervalSince1970: $0) }
        
        var entry:SimpleEntry = {
            if
                let mostRecentDownload,
                let formattedEurValue = mostRecentDownload["formattedEurValue"] as? String,
                let formattedChfValue = mostRecentDownload["formattedChfValue"] as? String,
                let preferredCurrency = mostRecentDownload["preferredCurrency"] as? String {
                
                // Cache is available.
                return SimpleEntry (
                    date: cachedAt ?? currentDate,
                    configuration: configuration,
                    eurValue: formattedEurValue,
                    chfValue: formattedChfValue,
                    currency: preferredCurrency,
                    weekPrices: (mostRecentDownload["weekPrices"] as? [Double])?.map { CGFloat($0) } ?? [],
                    lightningAddress: WidgetShare.lightningAddress
                )
            } else {
                // No cache is available.
                return SimpleEntry (
                    date: currentDate,
                    configuration: configuration,
                    eurValue: "N/A",
                    chfValue: "N/A",
                    currency: "€",
                    weekPrices: [],
                    lightningAddress: WidgetShare.lightningAddress
                )
            }
        }()
        
        // A reload doesn't always mean the prices moved — the app asks for one
        // whenever its shared values change, and the system asks for its own
        // reasons. Serve a recent cache rather than spending two requests on it;
        // the app is hitting the same endpoints at launch and the server rate
        // limits.
        // Only a cache in the chosen currency, with the week's prices, can stand in for a fetch.
        let chosenCurrency = WidgetShare.currency == "CHF" ? "CHF" : "€"
        let cacheIsUsable = entry.eurValue != "N/A" && entry.currency == chosenCurrency && !entry.weekPrices.isEmpty
        if cacheIsUsable, let cachedAt, (0..<900).contains(currentDate.timeIntervalSince(cachedAt)) {
            #if DEBUG
            print("Cached widget data is still fresh. Not fetching.")
            #endif
            return Timeline(entries: [entry], policy: .after(cachedAt.addingTimeInterval(7200)))
        }
        
        var newDataWasFetched = false
        
        do {
            let envUrl = URL(string: "\(BittrAPIEnvironment.baseURL)/price/btc")!
            let (data, _) = try await URLSession.shared.data(from: envUrl)
            
            if let json = try JSONSerialization.jsonObject(with: data) as? [String: Any], let actualEurValue = json["btc_eur"] as? String, let actualChfValue = json["btc_chf"] as? String {
                // Create an entry with the fetched data
                
                let formattedEurValue = formatEuroValue(actualEurValue)
                let formattedChfValue = formatEuroValue(actualChfValue)
                
                // Through the app group: an extension's own standard defaults
                // are its container, so the app's copy of this key isn't visible.
                var preferredCurrency = "€"
                if WidgetShare.currency == "CHF" {
                    preferredCurrency = "CHF"
                }
                
                #if DEBUG
                print("EUR value: \(formattedEurValue), CHF value: \(formattedChfValue), currency: \(preferredCurrency)")
                #endif
                
                // The week's history, for the medium widget's chart. Best
                // effort: on failure the previous series is kept rather than
                // blanking the chart.
                let rawCurrentValue = preferredCurrency == "CHF" ? actualChfValue : actualEurValue
                var weekPrices = await fetchWeekPrices(currency: preferredCurrency)
                if !weekPrices.isEmpty, let currentValue = Double(rawCurrentValue) {
                    // Finish on the value shown beside it, as the app's graph does.
                    weekPrices += [CGFloat(currentValue)]
                } else {
                    weekPrices = entry.weekPrices
                }
                
                // Cache latest data.
                let cacheDict:NSDictionary = [
                    "timestamp": currentDate.timeIntervalSince1970,
                    "formattedEurValue":formattedEurValue,
                    "formattedChfValue":formattedChfValue,
                    "preferredCurrency":preferredCurrency,
                    "weekPrices":weekPrices.map { Double($0) }
                ]
                UserDefaults.standard.setValue(cacheDict, forKey: "mostrecentwidgetdata")
                
                newDataWasFetched = true
                
                entry = SimpleEntry(
                    date: currentDate,
                    configuration: configuration,
                    eurValue: formattedEurValue,
                    chfValue: formattedChfValue,
                    currency: preferredCurrency,
                    weekPrices: weekPrices,
                    lightningAddress: WidgetShare.lightningAddress
                )
            }
        } catch {
            #if DEBUG
            print("Error fetching data: \(error.localizedDescription)")
            #endif
        }
        
        // Schedule next data download.
        let timeInterval:Double = {
            if newDataWasFetched {
                // Data was fetched. Fetch fresh data in 2 hours.
                return 7200
            } else {
                // Data couldn't be fetched. Try again in 30 minutes.
                return 1800
            }
        }()
        
        return Timeline(entries: [entry], policy: .after(currentDate.addingTimeInterval(timeInterval)))
    }
}

// The past week of daily prices, the same series the app's week graph plots.
func fetchWeekPrices(currency:String) async -> [CGFloat] {
    
    let pair = currency == "CHF" ? "chf" : "eur"
    
    guard
        let url = URL(string: "\(BittrAPIEnvironment.baseURL)/price/btc/historical/\(pair)"),
        let (data, _) = try? await URLSession.shared.data(from: url),
        let json = try? JSONSerialization.jsonObject(with: data) as? [NSDictionary],
        json.count > 2,
        // [2] is the daily series; see ValueViewController for the full payload.
        let rawPoints = json[2]["data"] as? [NSDictionary]
    else { return [] }
    
    let formatter = ISO8601DateFormatter()
    let cutoff = Calendar.current.date(byAdding: .day, value: -7, to: Date())!
    
    var prices = [CGFloat]()
    for eachPoint in rawPoints {
        guard
            let iso = eachPoint["time_iso8601"] as? String,
            let date = formatter.date(from: iso),
            cutoff < date,
            let priceString = eachPoint["price"] as? String,
            let price = Double(priceString)
        else { continue }
        prices += [CGFloat(price)]
    }
    
    // Drop the API's copy of the latest price.
    if !prices.isEmpty { prices.removeLast() }
    
    return prices
}

// Stand-in series for the gallery snapshot and the previews.
let sampleWeekPrices:[CGFloat] = [92100, 92800, 91400, 93600, 95200, 94100, 96800]

func formatEuroValue(_ actualEurValue: String) -> String {
    let formatter = NumberFormatter()
    formatter.numberStyle = .decimal // Automatically adds separators
    formatter.maximumFractionDigits = 0 // Round to whole numbers
    formatter.locale = Locale.current // Use current locale for separators
    
    // Convert string to number and format it
    if let number = Double(actualEurValue) {
        return formatter.string(from: NSNumber(value: round(number))) ?? "0"
    } else {
        return "0" // Fallback in case of invalid input
    }
}

struct SimpleEntry: TimelineEntry {
    let date: Date
    let configuration: ConfigurationAppIntent
    let eurValue: String
    let chfValue: String
    let currency: String
    let weekPrices: [CGFloat]
    let lightningAddress: String?
}

struct BittrWidgetEntryView : View {
    var entry: Provider.Entry
    
    @Environment(\.widgetFamily) private var family
    
    // Computed property for displayed value
    private var displayedValue: String {
        entry.currency == "CHF" ? entry.chfValue : entry.eurValue
    }
    
    // Change across the week's series, nil until it has loaded.
    private var weekChange: CGFloat? {
        guard let first = entry.weekPrices.first, let last = entry.weekPrices.last, first > 0 else { return nil }
        return (last - first) / first * 100
    }
    
    // The Value screen's profit view: 26pt tall, hugging its label, 13pt corner
    // radius, arrow and colours following gain or loss.
    @ViewBuilder private var profitView: some View {
        if let weekChange = self.weekChange {
            
            let percentage = "\(Int(weekChange)) %"
            let isLoss = percentage.contains("-")
            let tint = isLoss ? Color("LossText") : Color("ProfitText")
            
            HStack(spacing: 5) {
                // Rendered at its natural metrics, not .resizable(): resizing
                // an SF Symbol stretches the glyph into the frame and drops the
                // padding UIImageView keeps, which draws it noticeably larger.
                // 10.5pt matches the 11x11.65 the app's 11x16 aspect-fit box draws.
                Image(systemName: isLoss ? "arrow.down" : "arrow.up")
                    .font(.system(size: 10.5, weight: .regular))
                    .frame(width: 11, height: 16)
                    .foregroundColor(tint)
                
                Text(percentage)
                    .font(.custom("Gilroy-Regular", size: 14))
                    .foregroundColor(tint)
                    .lineLimit(1)
                    // The label sits a point below centre, as it does in the app.
                    .offset(y: 1)
            }
            .padding(.horizontal, 13)
            .frame(height: 26)
            .background(isLoss ? Color("LossBackground") : Color("ProfitBackground"))
            .clipShape(RoundedRectangle(cornerRadius: 13))
        }
    }
    
    // Shared by both sizes: small centres it, medium puts it top left.
    private var header: some View {
        HStack {
            Image("iconpiggy")
                .resizable()
                .scaledToFit()
                .frame(width: 16, height: 16)
                .padding(.trailing, 1)
                .padding(.leading, -3)
            Text("bitcoin value")
                .font(.custom("Gilroy-Bold", size: 16))
                .fontWeight(.bold)
                .foregroundColor(Color("WhiteOrYellow"))
                .font(.title3)
                .padding(.top, 3)
                .lineLimit(1)
        }
    }

    var body: some View {
        ZStack {
            ContainerRelativeShape().fill(Color("YellowOrDark2"))
            if family == .systemMedium {
                mediumLayout
            } else {
                smallLayout
            }
        }
        .padding(-20)
        .widgetURL(URL(string: "widget-deeplink://"))
    }
    
    private var smallLayout: some View {
        VStack {
            header
                .frame(maxWidth: .infinity, alignment: .top)
                .padding(.top, 20)
            
            Spacer()
            
            Text("\(entry.currency) \(displayedValue)")
                .font(.custom("Gilroy-Bold", size: 42))
                .minimumScaleFactor(0.5)
                .padding(.horizontal)
                .lineLimit(1)
                .padding(.top, 6)
                .padding(.leading, 3)
                .padding(.trailing, 3)
                .foregroundColor(Color("BlackOrWhite"))
            
            Spacer()
            
            HStack {
                Spacer()
                
                Text("\(entry.currency)")
                    .font(.custom("Gilroy-Bold", size: 18))
                    .fontWeight(.bold)
                    .foregroundColor(Color("WhiteOrYellow"))
                    .font(.title3)
                    .padding(.trailing, 23)
                    .padding(.bottom, 20)
            }
            
        }
        .frame(maxHeight: .infinity, alignment: .top)
    }
    
    // Header and chart down the left half, the value centred in the right. The
    // currency sits in the corner rather than under the value, so the value
    // centres on the widget instead of on the pair of them.
    private var mediumLayout: some View {
        ZStack {
            HStack(spacing: 14) {
                
                leftColumn
                    .frame(maxWidth: .infinity, alignment: .leading)
                
                if let lightningAddress = entry.lightningAddress {
                    qrCard(for: lightningAddress)
                } else {
                    valueStack
                        .frame(maxWidth: .infinity)
                }
            }
            .padding(20)
            
            // Same corner placement as the small widget, for the chart layout.
            if entry.lightningAddress == nil {
                currencyLabel
                    .padding(.trailing, 23)
                    .padding(.bottom, 20)
                    .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .bottomTrailing)
            }
        }
    }
    
    @ViewBuilder private var leftColumn: some View {
        if entry.lightningAddress == nil {
            VStack(alignment: .leading, spacing: 0) {
                // Lines the header up with the chart's leading edge below it.
                header
                    .padding(.leading, 5)
                
                GraphLine(values: entry.weekPrices)
                    .stroke(Color("WhiteOrYellow"), style: StrokeStyle(lineWidth: 4, lineCap: .round, lineJoin: .round))
                    .shadow(color: .black.opacity(0.35), radius: 6, x: 0, y: 5)
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
                    // Keeps the curve off the widget's leading and bottom edges.
                    .padding(EdgeInsets(top: 10, leading: 5, bottom: 10, trailing: 0))
            }
        } else {
            // Layered rather than stacked, so the value centres on the column
            // itself instead of on the gap left between the header and the
            // currency.
            ZStack {
                // Offset by half the profit view so the value, rather than the
                // pair of them, lines up with the middle of the widget.
                valueStack
                    // Centred on the box the icon and the currency symbol bound,
                    // not on the column: the icon's leading edge (the header's
                    // 5pt inset, less the 3pt the image hangs back by) through
                    // the symbol's trailing edge.
                    .padding(.trailing, 12)
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
                    .offset(y: weekChange == nil ? 0 : (26 + 8) / 2)
                
                header
                    .padding(.leading, 5)
                    .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
                
                currencyLabel
                    // Keeps it off the QR card, which the column now runs up to.
                    .padding(.trailing, 12)
                    .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .bottomTrailing)
            }
        }
    }
    
    private var valueStack: some View {
        VStack(spacing: 8) {
            // 32 renders at the size the small widget's 42 shrinks to: this
            // column is wide enough that it never scales, where the small
            // layout's narrower box always trims its 42 down.
            Text("\(entry.currency) \(displayedValue)")
                .font(.custom("Gilroy-Bold", size: 32))
                .minimumScaleFactor(0.5)
                .lineLimit(1)
                .foregroundColor(Color("BlackOrWhite"))
            
            profitView
        }
    }
    
    private var currencyLabel: some View {
        Text("\(entry.currency)")
            .font(.custom("Gilroy-Bold", size: 18))
            .fontWeight(.bold)
            .foregroundColor(Color("WhiteOrYellow"))
    }
    
    // The Receive screen's QR card: white, 8pt corners, the same shadow, and
    // the code inset inside it.
    private func qrCard(for address:String) -> some View {
        ZStack {
            RoundedRectangle(cornerRadius: 8)
                .fill(.white)
                .shadow(color: .black.opacity(0.1), radius: 10, x: 0, y: 7)
            
            if let code = qrCode(for: address) {
                Image(decorative: code, scale: 1)
                    .interpolation(.none)
                    .resizable()
                    .scaledToFit()
                    .padding(8)
            }
        }
        // Sized by its own square rather than claiming half the widget, so the
        // left column runs all the way up to the card and its contents centre
        // between the card and the widget's leading edge.
        .aspectRatio(1, contentMode: .fit)
        .frame(maxHeight: .infinity)
    }
}

struct BittrWidget: Widget {
    let kind: String = "BittrWidget"

    var body: some WidgetConfiguration {
        AppIntentConfiguration(kind: kind, intent: ConfigurationAppIntent.self, provider: Provider()) { entry in
            BittrWidgetEntryView(entry: entry)
                .containerBackground(.fill.tertiary, for: .widget)
        }
        .configurationDisplayName("Bittr bitcoin value")
        .description("See bitcoin's current value at a glance on your home screen.")
        .supportedFamilies([.systemSmall, .systemMedium])
    }
}

// The four states of shared/docs/widget-spec.md §3.2, in the order the capture runbook
// (shared/docs/widget-capture-runbook.md) refers to them. The preview harness takes these
// entries directly, so `N/A` needs no airplane mode and no cache clearing — scrub the
// canvas timeline and toggle the canvas appearance to get all four stills BIT-76 asks for.
#Preview(as: .systemSmall) {
    BittrWidget()
} timeline: {
    // 1 — populated, the spec's canonical price (also what `snapshot(for:in:)` hard-codes).
    SimpleEntry(date: .now, configuration: ConfigurationAppIntent(), eurValue: "94.250", chfValue: "91.000", currency: "€", weekPrices: sampleWeekPrices, lightningAddress: nil)
    // 2 — widest realistic string: the CHF prefix is 3 glyphs, so this is the worst case
    //     for minimumScaleFactor(0.5). See §6.2.
    SimpleEntry(date: .now, configuration: ConfigurationAppIntent(), eurValue: "100.000", chfValue: "100.000", currency: "CHF", weekPrices: sampleWeekPrices, lightningAddress: nil)
    // 3 — no cache and the fetch failed (§3.2 state 2), visually identical to placeholder().
    SimpleEntry(date: .now, configuration: ConfigurationAppIntent(), eurValue: "N/A", chfValue: "N/A", currency: "€", weekPrices: sampleWeekPrices, lightningAddress: nil)
    // 4 — malformed payload: formatEuroValue's "0" fallback (§3.2 state 5). Looks like a
    //     real price rather than an error, which is the point of keeping it visible here.
    SimpleEntry(date: .now, configuration: ConfigurationAppIntent(), eurValue: "0", chfValue: "0", currency: "€", weekPrices: sampleWeekPrices, lightningAddress: nil)
}

// The chart layout, for a user without a lightning address.
#Preview("Medium - chart", as: .systemMedium) {
    BittrWidget()
} timeline: {
    SimpleEntry(date: .now, configuration: ConfigurationAppIntent(), eurValue: "100.000", chfValue: "101.000", currency: "€", weekPrices: sampleWeekPrices, lightningAddress: nil)
    SimpleEntry(date: .now, configuration: ConfigurationAppIntent(), eurValue: "90.000", chfValue: "91.000", currency: "CHF", weekPrices: sampleWeekPrices, lightningAddress: nil)
}

// The QR layout, for a user signed up with Bittr.
#Preview("Medium - lightning address", as: .systemMedium) {
    BittrWidget()
} timeline: {
    SimpleEntry(date: .now, configuration: ConfigurationAppIntent(), eurValue: "100.000", chfValue: "101.000", currency: "€", weekPrices: sampleWeekPrices, lightningAddress: "blueoscar71@staging.getbittr.com")
    SimpleEntry(date: .now, configuration: ConfigurationAppIntent(), eurValue: "104.250", chfValue: "104.250", currency: "CHF", weekPrices: sampleWeekPrices, lightningAddress: "blueoscar71@staging.getbittr.com")
}
