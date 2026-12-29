import SwiftUI

struct PlatformView: View {
    @EnvironmentObject var appState: AppState
    @State private var showWebConsole = false
    @State private var confirmLogout = false

    var body: some View {
        NavigationView {
            List {
                Section("平台状态") {
                    if let rt = appState.runtime {
                        row("平台版本", rt.platformVersion)
                        row("数据库", rt.databaseBackend)
                        row("连接协议", (rt.httpsEnabled ?? false) ? "HTTPS" : "HTTP")
                        if let url = rt.publicBaseUrl, !url.isEmpty {
                            row("公网地址", url)
                        }
                        row("服务器时间", DateFormat.short(rt.serverTime))
                    } else {
                        HStack {
                            ProgressView()
                            Text("正在读取平台信息…").font(.system(size: 13)).foregroundColor(.secondary)
                        }
                    }
                }

                Section {
                    Button(action: { showWebConsole = true }) {
                        HStack {
                            Image(systemName: "safari.fill").foregroundColor(Theme.blue)
                            Text("打开完整网页控制台")
                            Spacer()
                            Image(systemName: "chevron.right").font(.system(size: 12)).foregroundColor(.secondary)
                        }
                    }
                } header: {
                    Text("完整功能")
                } footer: {
                    Text("转发规则、语音 ASR 参数、批量删除、API 令牌生成与教程说明等高级功能，可在内置网页控制台中操作。首次打开按提示登录一次即可。")
                }

                Section("当前连接") {
                    Text(appState.serverURL)
                        .font(.system(size: 13))
                        .foregroundColor(.secondary)
                        .lineLimit(1)
                }

                Section {
                    Button(action: { confirmLogout = true }) {
                        Text("退出当前账号")
                            .foregroundColor(Theme.red)
                            .frame(maxWidth: .infinity)
                    }
                }

                Section {
                    Text("Relay Hub 管理端 iOS 版 1.0.1\n使用 Apple ID 自签名有效期通常为 7 天，到期前用 Sideloadly 重新签名覆盖即可。")
                        .font(.system(size: 11)).foregroundColor(.secondary)
                }
            }
            .listStyle(.insetGrouped)
            .navigationTitle("平台")
            .refreshable { await appState.loadAll() }
        }
        .navigationViewStyle(StackNavigationViewStyle())
        .sheet(isPresented: $showWebConsole) {
            WebConsoleSheet(urlString: appState.serverURL)
        }
        .confirmationDialog("确认退出当前账号？", isPresented: $confirmLogout, titleVisibility: .visible) {
            Button("退出登录", role: .destructive) { appState.logout() }
            Button("取消", role: .cancel) {}
        }
    }

    private func row(_ k: String, _ v: String) -> some View {
        HStack {
            Text(k).foregroundColor(.secondary)
            Spacer()
            Text(v).multilineTextAlignment(.trailing)
        }
        .font(.system(size: 14))
    }
}
