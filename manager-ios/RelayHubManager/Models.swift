import Foundation
import SwiftUI

struct LoginResponse: Decodable {
    let token: String
    let username: String
}

struct AdminMessage: Codable, Identifiable, Hashable {
    let id: String
    let deviceId: String
    let receivedAt: String
    let createdAt: String?
    let messageDate: String?
    let sender: String?
    let body: String?
    let source: String?
    let simSlot: Int?
    let receivingPhoneMasked: String?
    let receivingIdentityStatus: String?
    let otpStatus: String?
    let otpCode: String?
    let readAt: String?

    var isRead: Bool { readAt != nil }

    var displaySender: String {
        let s = (sender ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        return s.isEmpty ? "未知发件人" : s
    }

    var sourceLabel: String {
        switch source ?? "" {
        case "android_app": return "App"
        case "root_module": return "Root模块"
        case "ios_shortcut": return "快捷指令"
        case "ios_webmessage": return "iOS插件"
        case "ve_tweak": return "VE插件"
        case "voice_call": return "语音通话"
        default: return source?.isEmpty == false ? (source ?? "") : "短信"
        }
    }
}

struct AccessCode: Codable, Identifiable, Hashable {
    let id: String
    let messageId: String
    let status: String
    let expiresAt: String
    let createdAt: String?
    let claimedAt: String?
    let sender: String?
    let bodyPreview: String?
    let source: String?
    let deviceId: String?

    var statusText: String {
        switch status {
        case "available": return "待领取"
        case "delivering": return "投递中"
        case "claimed": return "已领取"
        case "expired": return "已过期"
        default: return status
        }
    }

    var statusColor: Color {
        switch status {
        case "available": return Color.green
        case "delivering": return Color.blue
        case "claimed": return Color.gray
        default: return Color.orange
        }
    }
}

struct AdminDevice: Codable, Identifiable, Hashable {
    let id: String
    let name: String
    let clientType: String
    let active: Bool
    let online: Bool?
    let lastSeenAt: String?
    let clientVersion: String?
    let clientMode: String?

    var isOnline: Bool { (online ?? false) && active }

    var typeLabel: String {
        switch clientType {
        case "android_app": return "安卓采集端"
        case "root_module": return "Root 模块"
        case "ios_shortcut": return "苹果快捷指令"
        case "ios_webmessage": return "iOS 网页插件"
        case "ve_tweak": return "VE 插件"
        case "air724": return "724 取码器"
        case "air724_mqtt": return "724 MQTT"
        default: return clientType
        }
    }
}

struct SimProfile: Codable, Identifiable, Hashable {
    var id: String { "\(deviceId)-\(slotIndex)" }
    let deviceId: String
    let slotIndex: Int
    let subscriptionId: Int?
    let phoneNumberMasked: String?
    let carrierName: String?
    let source: String?
    let updatedAt: String?
}

struct RuntimeInfo: Codable {
    let platformVersion: String
    let databaseBackend: String
    let serverTime: String
    let publicBaseUrl: String?
    let httpsEnabled: Bool?
    let services: [String: String]?
}

struct ApiErrorInfo: Decodable {
    let code: String?
    let message: String?
}

struct ApiErrorEnvelope: Decodable {
    let error: ApiErrorInfo?
}

struct APIError: LocalizedError {
    let statusCode: Int
    let code: String
    let detail: String?

    var errorDescription: String? {
        if let detail = detail, !detail.isEmpty {
            return detail
        }
        if !code.isEmpty {
            return "HTTP \(statusCode)（\(code)）"
        }
        return "平台请求失败（HTTP \(statusCode)）"
    }
}

enum DateFormat {
    static func short(_ raw: String?) -> String {
        guard let raw = raw, !raw.isEmpty else { return "—" }
        let isoFrac = ISO8601DateFormatter()
        isoFrac.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
        let isoPlain = ISO8601DateFormatter()
        isoPlain.formatOptions = [.withInternetDateTime]
        if let date = isoFrac.date(from: raw) ?? isoPlain.date(from: raw) {
            let fmt = DateFormatter()
            fmt.dateFormat = "MM-dd HH:mm:ss"
            fmt.locale = Locale(identifier: "zh_CN")
            return fmt.string(from: date)
        }
        return String(raw.prefix(19)).replacingOccurrences(of: "T", with: " ")
    }
}

enum DeviceLabel {
    static func text(for id: String, devices: [AdminDevice]) -> String {
        if let found = devices.first(where: { $0.id == id }) {
            return found.name
        }
        return String(id.prefix(8))
    }
}
