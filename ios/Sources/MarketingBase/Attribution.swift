import Foundation

/// What a deep link carries: an ad click id and UTMs (SPEC.md → Attribution).
enum Attribution {
    static let clickParams = [
        "gclid", "gbraid", "wbraid", "fbclid", "ttclid", "msclkid", "li_fat_id", "li_click_id",
        "liclid", "epik", "pinclid", "pclid", "twclid", "sccid", "rdt_cid",
    ]
    static let utmParams = ["utm_source", "utm_medium", "utm_campaign", "utm_term", "utm_content"]
    static let lifetime: TimeInterval = 30 * 86_400

    struct Parsed: Equatable {
        var path: String
        /// Only the attribution parameters, as they were written, for the app_open url.
        var query: String
        var click: [String: String]
    }

    /// nil when the link carries no click id and no UTM: such a link changes nothing.
    static func parse(_ url: URL) -> Parsed? {
        guard let components = URLComponents(url: url, resolvingAgainstBaseURL: false) else { return nil }
        let scheme = (components.scheme ?? "").lowercased()
        var path: String
        if scheme == "http" || scheme == "https" {
            path = components.path.isEmpty ? "/" : components.path
        } else {
            // myapp://products/42 → /products/42 (the "host" is the first path segment).
            let host = components.host ?? ""
            let rest = components.path
            path = "/" + ([host] + rest.split(separator: "/").map(String.init)).filter { !$0.isEmpty }
                .joined(separator: "/")
        }
        var byLower: [String: String] = [:]
        var kept: [String] = []
        for item in components.queryItems ?? [] {
            let lower = item.name.lowercased()
            guard clickParams.contains(lower) || utmParams.contains(lower) else { continue }
            let value = (item.value ?? "").trimmingCharacters(in: .whitespaces)
            guard !value.isEmpty, byLower[lower] == nil else { continue }
            byLower[lower] = String(value.prefix(500))
            kept.append(percentEncoded(item))
        }
        var click: [String: String] = [:]
        if let first = clickParams.first(where: { byLower[$0] != nil }) {
            click["click_id"] = byLower[first]
            click["click_src"] = first
        }
        for name in utmParams { if let v = byLower[name] { click[name] = v } }
        if click.isEmpty { return nil }
        if path.isEmpty { path = "/" }
        return Parsed(path: path, query: kept.joined(separator: "&"), click: click)
    }

    private static func percentEncoded(_ item: URLQueryItem) -> String {
        var allowed = CharacterSet.urlQueryAllowed
        allowed.remove(charactersIn: "&=+")
        let name = item.name.addingPercentEncoding(withAllowedCharacters: allowed) ?? item.name
        let value = (item.value ?? "").addingPercentEncoding(withAllowedCharacters: allowed) ?? ""
        return "\(name)=\(value)"
    }
}
