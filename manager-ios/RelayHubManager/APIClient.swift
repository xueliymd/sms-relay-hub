import Foundation
import Combine
import SwiftUI

struct AlertItem: Identifiable {
    let id = UUID()
    let title: String
    let message: String
}

@MainActor
final class AppState: ObservableObject {
    @Published var serverURL: String {
        didSet { UserDefaults.standard.set(serverURL, forKey: "serverURL") }
    }
    @Published var token: String = "" {
        didSet { UserDefaults.standard.set(token, forKey: "adminToken") }
    }
    @Published var isLoggedIn = false
    @Published var isLoading = false
    @Published var notice: String? = nil
    @Published var errorBanner: String? = nil
    @Published var alertItem: AlertItem? = nil

    @Published var messages: [AdminMessage] = []
    @Published var otps: [AccessCode] = []
    @Published var devices: [AdminDevice] = []
    @Published var runtime: RuntimeInfo? = nil

    @Published var usernameInput: String = UserDefaults.standard.string(forKey: "username") ?? ""
    @Published var passwordInput: String = UserDefaults.standard.string(forKey: "password") ?? ""
    @Published var tokenInput: String = ""
    @Published var searchKeyword: String = ""
    @Published var filterDeviceId: String? = nil

    init() {
        let savedURL = UserDefaults.standard.string(forKey: "serverURL") ?? ""
        self.serverURL = savedURL
        let savedToken = UserDefaults.standard.string(forKey: "adminToken") ?? ""
        self.token = savedToken
        if !savedToken.isEmpty {
            Task { await self.validateSavedSession() }
        } else {
            let u = UserDefaults.standard.string(forKey: "username") ?? ""
            let p = UserDefaults.standard.string(forKey: "password") ?? ""
            if !u.isEmpty && !p.isEmpty {
                Task { try? await self.performLogin() }
            }
        }
    }

    private var normalizedBase: String {
        var s = serverURL.trimmingCharacters(in: .whitespacesAndNewlines)
        while s.hasSuffix("/") { s.removeLast() }
        if !s.lowercased().hasPrefix("http://") && !s.lowercased().hasPrefix("https://") {
            s = "https://" + s
        }
        return s
    }

    private func makeURL(path: String, query: [URLQueryItem] = []) throws -> URL {
        let trimmed = serverURL.trimmingCharacters(in: .whitespacesAndNewlines)
        if trimmed.isEmpty {
            throw APIError(statusCode: 0, code: "empty_url", detail: "请先填写或扫码填入平台地址")
        }
        guard let url = URL(string: normalizedBase + path) else {
            throw APIError(statusCode: 0, code: "invalid_url", detail: "平台地址格式不正确，请检查输入")
        }
        guard var comps = URLComponents(url: url, resolvingAgainstBaseURL: false) else {
            throw APIError(statusCode: 0, code: "invalid_url", detail: "平台地址解析失败")
        }
        if !query.isEmpty {
            comps.queryItems = (comps.queryItems ?? []) + query
        }
        guard let finalURL = comps.url else {
            throw APIError(statusCode: 0, code: "invalid_url", detail: "平台地址解析失败")
        }
        return finalURL
    }

    private func send<T: Decodable>(method: String, path: String, query: [URLQueryItem] = [], body: [String: Any]? = nil, auth: Bool = true, as type: T.Type) async throws -> T {
        let url = try makeURL(path: path, query: query)
        var req = URLRequest(url: url, timeoutInterval: 12)
        req.httpMethod = method
        req.setValue("application/json; charset=utf-8", forHTTPHeaderField: "Content-Type")
        req.setValue("RelayHubManager-iOS/1.0", forHTTPHeaderField: "User-Agent")
        if auth {
            req.setValue(token, forHTTPHeaderField: "X-Admin-Token")
        }
        if let body = body {
            req.httpBody = try JSONSerialization.data(withJSONObject: body, options: [])
        }
        let (data, resp) = try await URLSession.shared.data(for: req)
        guard let http = resp as? HTTPURLResponse else {
            throw APIError(statusCode: 0, code: "network", detail: "无法连接到服务器，请检查网络与平台地址")
        }
        if http.statusCode < 200 || http.statusCode >= 300 {
            var code = "http_\(http.statusCode)"
            var detail: String? = nil
            if let env = try? JSONDecoder().decode(ApiErrorEnvelope.self, from: data) {
                code = env.error?.code ?? code
                detail = env.error?.message
            } else if let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any], let d = obj["detail"] as? String {
                detail = d
            }
            throw APIError(statusCode: http.statusCode, code: code, detail: detail)
        }
        if type == EmptyResponse.self {
            return EmptyResponse() as! T
        }
        do {
            let decoder = JSONDecoder()
            decoder.keyDecodingStrategy = .convertFromSnakeCase
            return try decoder.decode(T.self, from: data)
        } catch {
            throw APIError(statusCode: http.statusCode, code: "invalid_response", detail: "服务器返回了无法解析的数据")
        }
    }

    struct EmptyResponse: Decodable {}

    func validateSavedSession() async {
        do {
            let _: RuntimeInfo = try await send(method: "GET", path: "/api/v1/admin/runtime", as: RuntimeInfo.self)
            isLoggedIn = true
            await loadAll()
        } catch {
            if !token.isEmpty {
                let u = UserDefaults.standard.string(forKey: "username") ?? ""
                let p = UserDefaults.standard.string(forKey: "password") ?? ""
                if !u.isEmpty && !p.isEmpty {
                    usernameInput = u
                    passwordInput = p
                    try? await performLogin()
                }
            }
            if !isLoggedIn {
                token = ""
            }
        }
    }

    func login(username: String, password: String) async throws {
        let body: [String: Any] = ["username": username, "password": password]
        let res: LoginResponse = try await send(method: "POST", path: "/api/v1/admin/login", body: body, auth: false, as: LoginResponse.self)
        token = res.token
        usernameInput = username
        UserDefaults.standard.set(username, forKey: "username")
        UserDefaults.standard.set(password, forKey: "password")
        serverURL = normalizedBase
        isLoggedIn = true
    }

    func performLogin() async throws {
        let u = usernameInput.trimmingCharacters(in: .whitespacesAndNewlines)
        let p = passwordInput
        isLoading = true
        errorBanner = nil
        defer { isLoading = false }
        do {
            try await login(username: u, password: p)
            await loadAll()
        } catch let e as APIError {
            errorBanner = e.errorDescription
            isLoggedIn = false
            throw e
        } catch {
            errorBanner = "无法连接平台：" + (error.localizedDescription)
            isLoggedIn = false
            throw error
        }
    }

    func loginByToken() async {
        let t = tokenInput.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !t.isEmpty else {
            errorBanner = "请先粘贴管理员 Token"
            return
        }
        isLoading = true
        errorBanner = nil
        token = t
        do {
            let _: RuntimeInfo = try await send(method: "GET", path: "/api/v1/admin/runtime", as: RuntimeInfo.self)
            serverURL = normalizedBase
            isLoggedIn = true
            tokenInput = ""
            await loadAll()
        } catch let e as APIError {
            token = ""
            isLoggedIn = false
            errorBanner = "Token 验证失败：" + (e.errorDescription ?? "无效")
        } catch {
            token = ""
            isLoggedIn = false
            errorBanner = "无法连接平台，请检查平台地址"
        }
        isLoading = false
    }

    func loginWithManagerTicket(ticket: String) async {
        let trimmedTicket = ticket.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmedTicket.isEmpty else {
            errorBanner = "二维码里缺少登录票据"
            return
        }
        isLoading = true
        errorBanner = nil
        notice = "正在通过管理端登录码登录…"
        do {
            let res: LoginResponse = try await send(method: "POST", path: "/api/v1/admin/manager-login/consume", body: ["ticket": trimmedTicket], auth: false, as: LoginResponse.self)
            token = res.token
            serverURL = normalizedBase
            isLoggedIn = true
            isLoading = false
            notice = "扫码登录成功（会话有效期 30 天）"
            await loadAll()
        } catch let e as APIError {
            token = ""
            isLoading = false
            isLoggedIn = false
            errorBanner = "扫码登录失败：" + (e.errorDescription ?? "登录码无效或已过期")
        } catch {
            token = ""
            isLoading = false
            isLoggedIn = false
            errorBanner = "扫码登录失败：无法连接平台，请检查网络与平台地址"
        }
    }

    func logout() {
        token = ""
        isLoggedIn = false
        messages = []
        otps = []
        devices = []
        runtime = nil
        notice = nil
        errorBanner = nil
        UserDefaults.standard.removeObject(forKey: "adminToken")
    }

    func handle<T>(_ result: Result<T, Error>, silentOn401: Bool = true) async -> T? {
        switch result {
        case .success(let value):
            return value
        case .failure(let err):
            let apiErr = err as? APIError
            if apiErr?.statusCode == 401 {
                let u = UserDefaults.standard.string(forKey: "username") ?? ""
                let p = UserDefaults.standard.string(forKey: "password") ?? ""
                if !u.isEmpty && !p.isEmpty {
                    usernameInput = u
                    passwordInput = p
                    do {
                        try await performLogin()
                        return nil
                    } catch {
                        // fall through to logout
                    }
                }
                logout()
                alertItem = AlertItem(title: "登录已过期", message: "请重新输入账号密码登录平台。")
            } else {
                let msg = apiErr?.errorDescription ?? err.localizedDescription
                errorBanner = msg
            }
            return nil
        }
    }

    func loadAll() async {
        isLoading = true
        errorBanner = nil
        async let rRuntime: Result<RuntimeInfo, Error> = runResult { try await self.send(method: "GET", path: "/api/v1/admin/runtime", as: RuntimeInfo.self) }
        async let rDevices: Result<[AdminDevice], Error> = runResult { try await self.loadDevicesRequest() }
        async let rMessages: Result<[AdminMessage], Error> = runResult { try await self.loadMessagesRequest() }
        async let rOtps: Result<[AccessCode], Error> = runResult { try await self.send(method: "GET", path: "/api/v1/admin/otps", as: [AccessCode].self) }
        let (resRuntime, resDevices, resMessages, resOtps) = await (rRuntime, rDevices, rMessages, rOtps)
        isLoading = false

        if let err = (resRuntime.failureError ?? resDevices.failureError ?? resMessages.failureError ?? resOtps.failureError) {
            let apiErr = err as? APIError
            if apiErr?.statusCode == 401 {
                logout()
                alertItem = AlertItem(title: "登录失效", message: "登录状态已过期，请重新登录。")
                return
            }
            errorBanner = apiErr?.errorDescription ?? err.localizedDescription
        }
        if case .success(let v) = resRuntime { runtime = v }
        if case .success(let v) = resDevices { devices = v }
        if case .success(let v) = resMessages { messages = v }
        if case .success(let v) = resOtps { otps = v }
    }

    private func runResult<T>(_ work: @escaping () async throws -> T) async -> Result<T, Error> {
        do { return .success(try await work()) } catch { return .failure(error) }
    }

    private func loadDevicesRequest() async throws -> [AdminDevice] {
        try await send(method: "GET", path: "/api/v1/admin/devices", as: [AdminDevice].self)
    }

    private func loadMessagesRequest() async throws -> [AdminMessage] {
        var q: [URLQueryItem] = [URLQueryItem(name: "limit", value: "300")]
        let kw = searchKeyword.trimmingCharacters(in: .whitespacesAndNewlines)
        if !kw.isEmpty {
            q.append(URLQueryItem(name: "keyword", value: kw))
        }
        if let dev = filterDeviceId, !dev.isEmpty {
            q.append(URLQueryItem(name: "device_id", value: dev))
        }
        return try await send(method: "GET", path: "/api/v1/admin/messages", query: q, as: [AdminMessage].self)
    }

    func refreshMessages() async {
        isLoading = true
        let r = await runResult { try await self.loadMessagesRequest() }
        isLoading = false
        if case .success(let list) = r {
            messages = list
            errorBanner = nil
            let kw = searchKeyword.trimmingCharacters(in: .whitespacesAndNewlines)
            notice = kw.isEmpty ? "已刷新 \(list.count) 条短信" : "关键词「\(kw)」命中 \(list.count) 条"
        } else if case .failure(let err) = r {
            let apiErr = err as? APIError
            if apiErr?.statusCode == 401 {
                logout()
                alertItem = AlertItem(title: "登录失效", message: "请重新登录平台。")
            } else {
                errorBanner = apiErr?.errorDescription ?? err.localizedDescription
            }
        }
    }

    func search(keyword: String) async {
        searchKeyword = keyword
        isLoading = true
        let r = await runResult { try await self.loadMessagesRequest() }
        isLoading = false
        if case .success(let list) = r {
            messages = list
            notice = keyword.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
                ? "显示最新 \(list.count) 条短信"
                : "「\(keyword)」共匹配 \(list.count) 条"
            errorBanner = nil
        } else if case .failure(let err) = r {
            let apiErr = err as? APIError
            errorBanner = apiErr?.errorDescription ?? err.localizedDescription
        }
    }

    func markRead(_ msg: AdminMessage, read: Bool) async {
        let action = read ? "read" : "unread"
        let r = await runResult {
            try await self.send(method: "POST", path: "/api/v1/admin/messages/\(msg.id)/\(action)", as: AdminMessage.self) as AdminMessage
        }
        if let updated = await handle(r) {
            if let idx = messages.firstIndex(where: { $0.id == updated.id }) {
                messages[idx] = updated
            }
        }
    }

    func deleteMessage(_ msg: AdminMessage) async {
        let r = await runResult {
            try await self.send(method: "DELETE", path: "/api/v1/admin/messages/\(msg.id)", as: EmptyResponse.self) as EmptyResponse
        }
        if await handle(r) != nil {
            messages.removeAll { $0.id == msg.id }
            notice = "已删除该平台记录（不影响手机本地短信）"
        }
    }

    func fetchSimProfiles(deviceId: String) async -> [SimProfile] {
        let r = await runResult { try await self.send(method: "GET", path: "/api/v1/admin/devices/\(deviceId)/sim-profiles", as: [SimProfile].self) }
        if let list = await handle(r) {
            return list
        }
        return []
    }

    func openVoiceWindow(deviceId: String, ttl: Int) async {
        let r = await runResult {
            try await self.send(method: "POST", path: "/api/v1/admin/devices/\(deviceId)/voice-window", body: ["ttl_seconds": ttl], as: [String: JSONValue].self)
        }
        if await handle(r) != nil {
            alertItem = AlertItem(title: "语音窗口已开启", message: "设备将在 \(ttl) 秒窗口期内按策略接听来电并录音识别。")
        }
    }

    func sendCommand(deviceId: String, type: String, label: String) async {
        let r = await runResult {
            try await self.send(method: "POST", path: "/api/v1/admin/devices/\(deviceId)/commands", body: ["command_type": type], as: [String: JSONValue].self)
        }
        if await handle(r) != nil {
            alertItem = AlertItem(title: "指令已下发", message: "「\(label)」指令已投递到设备队列，请稍后在网页控制台查看执行结果。")
        }
    }
}

extension Result {
    var failureError: Error? {
        if case .failure(let err) = self { return err }
        return nil
    }
}

enum JSONValue: Codable {
    case string(String)
    case number(Double)
    case bool(Bool)
    case object([String: JSONValue])
    case array([JSONValue])
    case null

    init(from decoder: Decoder) throws {
        let c = try decoder.singleValueContainer()
        if c.decodeNil() { self = .null }
        else if let b = try? c.decode(Bool.self) { self = .bool(b) }
        else if let n = try? c.decode(Double.self) { self = .number(n) }
        else if let s = try? c.decode(String.self) { self = .string(s) }
        else if let a = try? c.decode([JSONValue].self) { self = .array(a) }
        else if let o = try? c.decode([String: JSONValue].self) { self = .object(o) }
        else { self = .null }
    }

    func encode(to encoder: Encoder) throws {
        var c = encoder.singleValueContainer()
        switch self {
        case .string(let s): try c.encode(s)
        case .number(let n): try c.encode(n)
        case .bool(let b): try c.encode(b)
        case .object(let o): try c.encode(o)
        case .array(let a): try c.encode(a)
        case .null: try c.encodeNil()
        }
    }
}
