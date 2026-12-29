import SwiftUI

struct OtpsView: View {
    @EnvironmentObject var appState: AppState

    var body: some View {
        VStack(spacing: 0) {
            HStack {
                VStack(alignment: .leading, spacing: 2) {
                    Text("取码记录").font(.system(size: 28, weight: .bold))
                    Text("查看验证码是否被脚本领取").font(.system(size: 12)).foregroundColor(.secondary)
                }
                Spacer()
                Button(action: { Task { await appState.loadAll() } }) {
                    Label("刷新", systemImage: "arrow.clockwise")
                        .font(.system(size: 14, weight: .semibold))
                        .padding(.horizontal, 14).padding(.vertical, 8)
                        .background(Theme.softBlue).foregroundColor(Theme.blue).cornerRadius(18)
                }
            }
            .padding(.horizontal, 16).padding(.top, 8).padding(.bottom, 6)

            if let err = appState.errorBanner {
                NoticeBanner(text: err, isError: true)
            }

            List {
                Section {
                    ForEach(appState.otps) { item in
                        VStack(alignment: .leading, spacing: 6) {
                            HStack {
                                Text(item.statusText)
                                    .font(.system(size: 12, weight: .semibold))
                                    .foregroundColor(item.statusColor)
                                    .padding(.horizontal, 8).padding(.vertical, 2)
                                    .background(item.statusColor.opacity(0.12)).cornerRadius(6)
                                Text(item.sender ?? "未知发件人").font(.system(size: 14, weight: .semibold))
                                Spacer()
                                Text(DateFormat.short(item.createdAt))
                                    .font(.system(size: 11)).foregroundColor(.secondary)
                            }
                            if let preview = item.bodyPreview, !preview.isEmpty {
                                Text(preview).font(.system(size: 13)).foregroundColor(.primary).lineLimit(2)
                            }
                            HStack {
                                Text("过期时间：\(DateFormat.short(item.expiresAt))")
                                    .font(.system(size: 11)).foregroundColor(.secondary)
                                if let claimed = item.claimedAt, !claimed.isEmpty {
                                    Text("领取于 \(DateFormat.short(claimed))")
                                        .font(.system(size: 11)).foregroundColor(.secondary)
                                }
                            }
                        }
                        .padding(.vertical, 4)
                    }
                } footer: {
                    Text("说明：取码记录页只显示生命周期状态与来源摘要；仍有效且未领取的验证码可在「短信」页直接点击「码: xxx」复制。此处查看脚本是否已成功领走。")
                }
            }
            .listStyle(.insetGrouped)
            .refreshable { await appState.loadAll() }
            .overlay {
                if appState.otps.isEmpty && !appState.isLoading {
                    Text("暂无取码记录").font(.system(size: 14)).foregroundColor(.secondary)
                }
            }
        }
        .background(Theme.pageBg.ignoresSafeArea())
    }
}
