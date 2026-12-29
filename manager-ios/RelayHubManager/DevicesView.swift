import SwiftUI

struct DevicesView: View {
    @EnvironmentObject var appState: AppState
    @State private var selectedDevice: AdminDevice? = nil

    var body: some View {
        VStack(spacing: 0) {
            HStack {
                VStack(alignment: .leading, spacing: 2) {
                    Text("设备").font(.system(size: 28, weight: .bold))
                    Text("已接入平台的所有采集设备").font(.system(size: 12)).foregroundColor(.secondary)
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
                ForEach(appState.devices) { dev in
                    Button(action: { selectedDevice = dev }) {
                        HStack(spacing: 12) {
                            Circle()
                                .fill(dev.isOnline ? Color.green : Color.gray.opacity(0.5))
                                .frame(width: 10, height: 10)
                            VStack(alignment: .leading, spacing: 4) {
                                Text(dev.name).font(.system(size: 16, weight: .semibold)).foregroundColor(.primary)
                                HStack(spacing: 8) {
                                    Text(dev.typeLabel).font(.system(size: 12)).foregroundColor(Theme.blue)
                                    if let ver = dev.clientVersion, !ver.isEmpty {
                                        Text("v\(ver)").font(.system(size: 11)).foregroundColor(.secondary)
                                    }
                                }
                            }
                            Spacer()
                            VStack(alignment: .trailing, spacing: 4) {
                                Text(dev.isOnline ? "在线" : (dev.active ? "离线" : "已停用"))
                                    .font(.system(size: 12, weight: .medium))
                                    .foregroundColor(dev.isOnline ? .green : .secondary)
                                Text(DateFormat.short(dev.lastSeenAt))
                                    .font(.system(size: 10)).foregroundColor(.secondary)
                            }
                        }
                        .padding(.vertical, 4)
                    }
                    .buttonStyle(.plain)
                }
            }
            .listStyle(.insetGrouped)
            .refreshable { await appState.loadAll() }
            .overlay {
                if appState.devices.isEmpty && !appState.isLoading {
                    Text("暂无已注册设备").font(.system(size: 14)).foregroundColor(.secondary)
                }
            }
        }
        .background(Theme.pageBg.ignoresSafeArea())
        .sheet(item: $selectedDevice) { dev in
            DeviceDetailView(device: dev).environmentObject(appState)
        }
    }
}

struct DeviceDetailView: View {
    @EnvironmentObject var appState: AppState
    @Environment(\.presentationMode) var presentationMode
    let device: AdminDevice
    @State private var profiles: [SimProfile] = []
    @State private var loadingSim = true

    var body: some View {
        NavigationView {
            List {
                Section("基本信息") {
                    infoRow("设备名称", device.name)
                    infoRow("类型", device.typeLabel)
                    infoRow("状态", device.isOnline ? "在线" : "离线")
                    if let ver = device.clientVersion { infoRow("客户端版本", ver) }
                    infoRow("最后活跃", DateFormat.short(device.lastSeenAt))
                }

                Section("SIM 卡档案") {
                    if loadingSim {
                        ProgressView()
                    } else if profiles.isEmpty {
                        Text("尚未上报 SIM 档案").font(.system(size: 13)).foregroundColor(.secondary)
                    } else {
                        ForEach(profiles) { p in
                            VStack(alignment: .leading, spacing: 4) {
                                Text("卡槽 \(p.slotIndex + 1) · \(p.carrierName ?? "未知运营商")")
                                    .font(.system(size: 14, weight: .semibold))
                                Text("号码：\(p.phoneNumberMasked ?? "未识别")" + (p.subscriptionId != nil ? " · subId \(p.subscriptionId!)" : ""))
                                    .font(.system(size: 13)).foregroundColor(.secondary)
                            }
                        }
                    }
                }

                Section {
                    Button("开启语音接听窗口（180 秒）") {
                        Task { await appState.openVoiceWindow(deviceId: device.id, ttl: 180) }
                    }
                    Button("查询设备电量（远程指令）") {
                        Task { await appState.sendCommand(deviceId: device.id, type: "query_battery", label: "查询电量") }
                    }
                    Button("触发设备立即上传积压短信") {
                        Task { await appState.sendCommand(deviceId: device.id, type: "trigger_upload", label: "触发立即上传") }
                    }
                } header: {
                    Text("远程控制")
                } footer: {
                    Text("支持安卓采集端与 Root 模块指令。设备执行结果可在「平台 → 完整网页控制台」远程控制页查看。")
                }
            }
            .listStyle(.insetGrouped)
            .navigationTitle(device.name)
            .navigationBarTitleDisplayMode(.inline)
            .navigationBarItems(trailing: Button("关闭") { presentationMode.wrappedValue.dismiss() })
        }
        .task {
            profiles = await appState.fetchSimProfiles(deviceId: device.id)
            loadingSim = false
        }
    }

    private func infoRow(_ k: String, _ v: String) -> some View {
        HStack {
            Text(k).foregroundColor(.secondary)
            Spacer()
            Text(v)
        }
        .font(.system(size: 14))
    }
}
