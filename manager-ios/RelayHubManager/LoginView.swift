import SwiftUI

struct LoginView: View {
    @EnvironmentObject var appState: AppState
    @State private var showScanner = false

    var body: some View {
        ZStack {
            Theme.pageBg.ignoresSafeArea()
            ScrollView {
                VStack(spacing: 20) {
                    VStack(spacing: 10) {
                        Image(systemName: "shield.lefthalf.filled.badge.checkmark")
                            .font(.system(size: 56))
                            .foregroundColor(Theme.blue)
                        Text("Relay Hub 管理端")
                            .font(.system(size: 26, weight: .bold))
                        Text("连接你的短信中转平台，随时随地查短信与验证码")
                            .font(.system(size: 14))
                            .foregroundColor(.secondary)
                    }
                    .padding(.top, 36)

                    VStack(spacing: 14) {
                        VStack(alignment: .leading, spacing: 6) {
                            Text("平台地址").font(.system(size: 13, weight: .medium)).foregroundColor(.secondary)
                            HStack {
                                TextField("https://你的平台域名", text: $appState.serverURL)
                                    .keyboardType(.URL)
                                    .autocapitalization(.none)
                                    .disableAutocorrection(true)
                                    .padding(12)
                                    .background(Color(UIColor.systemBackground))
                                    .cornerRadius(10)
                                Button(action: { showScanner = true }) {
                                    Image(systemName: "qrcode.viewfinder")
                                        .font(.system(size: 26))
                                        .foregroundColor(Theme.blue)
                                        .padding(8)
                                }
                            }
                            Text("点右侧二维码扫「管理端登录码」可直接登录，扫设备码可填地址").font(.system(size: 11)).foregroundColor(.secondary)
                        }

                        VStack(alignment: .leading, spacing: 6) {
                            Text("管理员账号").font(.system(size: 13, weight: .medium)).foregroundColor(.secondary)
                            TextField("管理员用户名", text: $appState.usernameInput)
                                .autocapitalization(.none)
                                .disableAutocorrection(true)
                                .padding(12)
                                .background(Color(UIColor.systemBackground))
                                .cornerRadius(10)
                        }

                        VStack(alignment: .leading, spacing: 6) {
                            Text("管理员密码").font(.system(size: 13, weight: .medium)).foregroundColor(.secondary)
                            SecureField("管理员密码", text: $appState.passwordInput)
                                .padding(12)
                                .background(Color(UIColor.systemBackground))
                                .cornerRadius(10)
                        }

                        Button(action: {
                            Task { _ = try? await appState.performLogin() }
                        }) {
                            HStack {
                                if appState.isLoading {
                                    ProgressView().progressViewStyle(CircularProgressViewStyle(tint: .white)).padding(.trailing, 4)
                                }
                                Text(appState.isLoading ? "正在连接…" : "登录平台")
                            }
                            .primaryCapsule()
                        }
                        .disabled(appState.isLoading)

                        if let err = appState.errorBanner {
                            Text(err)
                                .font(.system(size: 13))
                                .foregroundColor(Theme.red)
                                .frame(maxWidth: .infinity, alignment: .leading)
                                .padding(10)
                                .background(Theme.softRed)
                                .cornerRadius(10)
                        } else if let notice = appState.notice {
                            Text(notice)
                                .font(.system(size: 13))
                                .foregroundColor(Theme.blue)
                                .frame(maxWidth: .infinity, alignment: .leading)
                                .padding(10)
                                .background(Theme.softBlue)
                                .cornerRadius(10)
                        }

                        Divider().padding(.vertical, 6)

                        Text("或粘贴管理员 Token 直接登录").font(.system(size: 12)).foregroundColor(.secondary)
                        SecureField("管理员 Token / 会话 Token", text: $appState.tokenInput)
                            .autocapitalization(.none)
                            .disableAutocorrection(true)
                            .padding(12)
                            .background(Color(UIColor.systemBackground))
                            .cornerRadius(10)
                        Button(action: {
                            Task { await appState.loginByToken() }
                        }) {
                            Text("使用 Token 登录")
                                .font(.system(size: 15, weight: .semibold))
                                .foregroundColor(Theme.blue)
                                .frame(maxWidth: .infinity)
                                .padding(.vertical, 11)
                                .background(Theme.softBlue)
                                .cornerRadius(12)
                        }
                        .disabled(appState.isLoading)
                    }
                    .padding(18)
                    .background(Color(UIColor.secondarySystemGroupedBackground))
                    .cornerRadius(20)
                    .padding(.horizontal, 20)

                    Text("苹果自签名版 v1.0.1 · 与安卓管理端同源接口")
                        .font(.system(size: 12))
                        .foregroundColor(.secondary)
                        .padding(.bottom, 24)
                }
            }
        }
        .sheet(isPresented: $showScanner) {
            QRScannerSheet { value in
                showScanner = false
                applyScanned(value)
            }
        }
    }

    private func applyScanned(_ raw: String) {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        appState.errorBanner = nil
        if let data = trimmed.data(using: .utf8),
           let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any] {
            let type = obj["type"] as? String ?? ""
            let urlStr = (obj["url"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
            if type == "sms-relay-manager-login", let ticket = obj["ticket"] as? String, !ticket.isEmpty {
                if !urlStr.isEmpty { appState.serverURL = urlStr }
                Task { await appState.loginWithManagerTicket(ticket: ticket) }
                return
            }
            if !urlStr.isEmpty {
                appState.serverURL = urlStr
                if type == "sms-relay-enroll" {
                    appState.notice = "这是采集设备配置二维码，已填入平台地址。请手动输入管理员账号密码登录，或到网页后台右上角点「管理端登录码」扫码一键登录。"
                } else {
                    appState.notice = "已填入二维码中的平台地址，请输入管理员账号密码登录。"
                }
                return
            }
        }
        if trimmed.lowercased().hasPrefix("http://") || trimmed.lowercased().hasPrefix("https://") {
            appState.serverURL = trimmed
            appState.notice = "已填入平台地址，请输入管理员账号密码登录"
        } else {
            appState.serverURL = trimmed
            appState.notice = nil
        }
    }
}
