import SwiftUI

struct MessagesView: View {
    @EnvironmentObject var appState: AppState
    @State private var selectedMessage: AdminMessage? = nil
    @State private var searchInput: String = ""

    var body: some View {
        VStack(spacing: 0) {
            HStack {
                VStack(alignment: .leading, spacing: 2) {
                    Text("短信").font(.system(size: 28, weight: .bold))
                    Text(appState.searchKeyword.isEmpty ? "实时短信与验证码管理" : "正文关键词搜索中")
                        .font(.system(size: 12)).foregroundColor(.secondary)
                }
                Spacer()
                Button(action: { Task { await appState.loadAll() } }) {
                    Label("刷新", systemImage: "arrow.clockwise")
                        .font(.system(size: 14, weight: .semibold))
                        .padding(.horizontal, 14).padding(.vertical, 8)
                        .background(Theme.softBlue).foregroundColor(Theme.blue).cornerRadius(18)
                }
            }
            .padding(.horizontal, 16)
            .padding(.top, 8)
            .padding(.bottom, 6)
            .background(Theme.pageBg)

            if let err = appState.errorBanner {
                NoticeBanner(text: err, isError: true)
            } else if let notice = appState.notice {
                NoticeBanner(text: notice, isError: false)
            }

            VStack(spacing: 8) {
                HStack(spacing: 10) {
                    HStack {
                        Image(systemName: "magnifyingglass").foregroundColor(.secondary)
                        TextField("搜索正文关键词，如：驿站、123", text: $searchInput)
                            .autocapitalization(.none)
                            .disableAutocorrection(true)
                            .onSubmit { Task { await appState.search(keyword: searchInput) } }
                    }
                    .padding(10)
                    .background(Color(UIColor.secondarySystemGroupedBackground))
                    .cornerRadius(12)

                    Button(action: { Task { await appState.search(keyword: searchInput) } }) {
                        Text("搜索")
                            .font(.system(size: 15, weight: .semibold))
                            .foregroundColor(.white)
                            .padding(.horizontal, 18).padding(.vertical, 10)
                            .background(Theme.blue).cornerRadius(12)
                    }

                    if !searchInput.isEmpty || !appState.searchKeyword.isEmpty {
                        Button(action: {
                            searchInput = ""
                            Task { await appState.search(keyword: "") }
                        }) {
                            Text("清除")
                                .font(.system(size: 14))
                                .foregroundColor(Theme.blue)
                                .padding(.horizontal, 12).padding(.vertical, 10)
                                .background(Theme.softBlue).cornerRadius(12)
                        }
                    }
                }

                HStack {
                    Menu {
                        Button(action: {
                            appState.filterDeviceId = nil
                            Task { await appState.search(keyword: searchInput) }
                        }) {
                            Text("全部设备")
                        }
                        ForEach(appState.devices) { dev in
                            Button(action: {
                                appState.filterDeviceId = dev.id
                                Task { await appState.search(keyword: searchInput) }
                            }) {
                                Text(dev.name)
                            }
                        }
                    } label: {
                        HStack(spacing: 4) {
                            Text("设备：" + (appState.filterDeviceId.flatMap { id in appState.devices.first(where: { $0.id == id })?.name } ?? "全部设备"))
                                .font(.system(size: 13)).foregroundColor(.primary)
                            Image(systemName: "chevron.down").font(.system(size: 10)).foregroundColor(.secondary)
                        }
                        .padding(.horizontal, 10).padding(.vertical, 6)
                        .background(Color(UIColor.secondarySystemGroupedBackground)).cornerRadius(8)
                    }
                    Spacer()
                    Text("显示 \(appState.messages.count) 条").font(.system(size: 12)).foregroundColor(.secondary)
                }
            }
            .padding(.horizontal, 16)
            .padding(.vertical, 6)
            .background(Theme.pageBg)

            List {
                if appState.messages.isEmpty && !appState.isLoading {
                    Text(appState.searchKeyword.isEmpty ? "暂无短信记录" : "没有匹配「\(appState.searchKeyword)」的短信")
                        .font(.system(size: 14)).foregroundColor(.secondary)
                        .frame(maxWidth: .infinity, alignment: .center)
                        .padding(.vertical, 32)
                        .listRowBackground(Color.clear)
                }
                ForEach(appState.messages) { msg in
                    MessageRow(msg: msg, deviceName: DeviceLabel.text(for: msg.deviceId, devices: appState.devices)) {
                        Task { await appState.search(keyword: msg.otpCode ?? "") }
                    } onTapCode: {
                        if let code = msg.otpCode {
                            UIPasteboard.general.string = code
                            appState.notice = "已复制验证码 \(code)"
                        }
                    }
                    .contentShape(Rectangle())
                    .onTapGesture {
                        selectedMessage = msg
                    }
                    .swipeActions(edge: .trailing, allowsFullSwipe: false) {
                        Button(role: .destructive) {
                            Task { await appState.deleteMessage(msg) }
                        } label: {
                            Label("删除", systemImage: "trash")
                        }
                        Button {
                            Task { await appState.markRead(msg, read: !msg.isRead) }
                        } label: {
                            Label(msg.isRead ? "标未读" : "标已读", systemImage: "envelope")
                        }
                        .tint(.blue)
                    }
                }
            }
            .listStyle(.insetGrouped)
            .refreshable {
                await appState.loadAll()
            }
        }
        .background(Theme.pageBg.ignoresSafeArea())
        .sheet(item: $selectedMessage) { msg in
            MessageDetailView(msg: msg, deviceName: DeviceLabel.text(for: msg.deviceId, devices: appState.devices))
                .environmentObject(appState)
        }
    }

}

struct MessageRow: View {
    let msg: AdminMessage
    let deviceName: String
    let onSearchOtp: () -> Void
    let onTapCode: () -> Void

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack {
                Text(msg.displaySender)
                    .font(.system(size: 15, weight: .semibold))
                Spacer()
                Text(DateFormat.short(msg.messageDate ?? msg.receivedAt))
                    .font(.system(size: 11)).foregroundColor(.secondary)
            }
            Text(msg.body ?? "")
                .font(.system(size: 14))
                .foregroundColor(.primary)
                .lineLimit(3)
            HStack(spacing: 6) {
                Text(msg.sourceLabel)
                    .font(.system(size: 10, weight: .medium))
                    .padding(.horizontal, 6).padding(.vertical, 2)
                    .background(Theme.softBlue).foregroundColor(Theme.blue).cornerRadius(4)
                if let slot = msg.simSlot {
                    Text("SIM \(slot + 1)")
                        .font(.system(size: 10)).foregroundColor(.secondary)
                }
                Text(msg.receivingPhoneMasked ?? "未设置")
                    .font(.system(size: 11)).foregroundColor(.secondary)
                Spacer()
                if let code = msg.otpCode, !code.isEmpty {
                    Button(action: onTapCode) {
                        Text("码: \(code)")
                            .font(.system(size: 12, weight: .bold))
                            .foregroundColor(.green)
                            .padding(.horizontal, 8).padding(.vertical, 3)
                            .background(Color.green.opacity(0.12)).cornerRadius(6)
                    }
                    .buttonStyle(.borderless)
                }
            }
        }
        .padding(.vertical, 4)
    }
}

struct MessageDetailView: View {
    @EnvironmentObject var appState: AppState
    @Environment(\.presentationMode) var presentationMode
    let msg: AdminMessage
    let deviceName: String

    var body: some View {
        NavigationView {
            ScrollView {
                VStack(alignment: .leading, spacing: 16) {
                    VStack(alignment: .leading, spacing: 8) {
                        Text(msg.displaySender).font(.system(size: 18, weight: .bold))
                        Text("接收时间：\(DateFormat.short(msg.receivedAt))")
                            .font(.system(size: 13)).foregroundColor(.secondary)
                        Text("来源设备：\(deviceName)（\(msg.sourceLabel)）")
                            .font(.system(size: 13)).foregroundColor(.secondary)
                        Text("接收号码：\(msg.receivingPhoneMasked ?? "未设置")" + (msg.simSlot != nil ? " · SIM \((msg.simSlot ?? 0) + 1)" : ""))
                            .font(.system(size: 13)).foregroundColor(.secondary)
                    }
                    .padding(16)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .background(Color(UIColor.secondarySystemGroupedBackground)).cornerRadius(14)

                    VStack(alignment: .leading, spacing: 10) {
                        Text("短信正文").font(.system(size: 13, weight: .medium)).foregroundColor(.secondary)
                        Text(msg.body ?? "")
                            .font(.system(size: 16))
                            .textSelection(.enabled)
                            .frame(maxWidth: .infinity, alignment: .leading)
                    }
                    .padding(16)
                    .background(Color(UIColor.secondarySystemGroupedBackground)).cornerRadius(14)

                    if let code = msg.otpCode, !code.isEmpty {
                        Button(action: {
                            UIPasteboard.general.string = code
                        }) {
                            HStack {
                                Image(systemName: "doc.on.doc")
                                Text("验证码：\(code)（点我复制）").font(.system(size: 16, weight: .bold))
                            }
                            .foregroundColor(.white)
                            .frame(maxWidth: .infinity).padding(.vertical, 13)
                            .background(Color.green).cornerRadius(12)
                        }
                    }

                    Button(action: {
                        UIPasteboard.general.string = msg.body ?? ""
                    }) {
                        Text("复制短信全文")
                            .font(.system(size: 15, weight: .semibold))
                            .foregroundColor(Theme.blue)
                            .frame(maxWidth: .infinity).padding(.vertical, 12)
                            .background(Theme.softBlue).cornerRadius(12)
                    }

                    HStack(spacing: 12) {
                        Button(action: {
                            Task {
                                await appState.markRead(msg, read: !msg.isRead)
                                presentationMode.wrappedValue.dismiss()
                            }
                        }) {
                            Text(msg.isRead ? "标为未读" : "标为已读")
                                .font(.system(size: 15)).foregroundColor(Theme.blue)
                                .frame(maxWidth: .infinity).padding(.vertical, 12)
                                .background(Theme.softBlue).cornerRadius(12)
                        }
                        Button(action: {
                            Task {
                                await appState.deleteMessage(msg)
                                presentationMode.wrappedValue.dismiss()
                            }
                        }) {
                            Text("删除记录")
                                .font(.system(size: 15)).foregroundColor(Theme.red)
                                .frame(maxWidth: .infinity).padding(.vertical, 12)
                                .background(Theme.softRed).cornerRadius(12)
                        }
                    }
                    Text("删除仅清除平台保存的记录，不会删除手机本地短信。")
                        .font(.system(size: 11)).foregroundColor(.secondary)
                }
                .padding(16)
            }
            .background(Theme.pageBg.ignoresSafeArea())
            .navigationTitle("短信详情")
            .navigationBarTitleDisplayMode(.inline)
            .navigationBarItems(trailing: Button("关闭") { presentationMode.wrappedValue.dismiss() })
        }
    }
}
