import SwiftUI

enum Theme {
    static let blue = Color(red: 0.145, green: 0.388, blue: 0.922)
    static let deepBlue = Color(red: 0.11, green: 0.29, blue: 0.74)
    static let softBlue = Color(red: 0.93, green: 0.96, blue: 1.0)
    static let softRed = Color(red: 0.99, green: 0.92, blue: 0.93)
    static let red = Color(red: 0.78, green: 0.18, blue: 0.22)
    static let pageBg = Color(UIColor.systemGroupedBackground)
}

struct PrimaryButtonStyleModifier: ViewModifier {
    func body(content: Content) -> some View {
        content
            .font(.system(size: 16, weight: .semibold))
            .foregroundColor(.white)
            .frame(maxWidth: .infinity)
            .padding(.vertical, 13)
            .background(Theme.blue)
            .cornerRadius(14)
    }
}

extension View {
    func primaryCapsule() -> some View {
        self.modifier(PrimaryButtonStyleModifier())
    }
}

struct NoticeBanner: View {
    let text: String
    let isError: Bool

    var body: some View {
        HStack(alignment: .top, spacing: 8) {
            Text(text)
                .font(.system(size: 13))
                .foregroundColor(isError ? Theme.red : Theme.blue)
                .frame(maxWidth: .infinity, alignment: .leading)
                .multilineTextAlignment(.leading)
        }
        .padding(.horizontal, 14)
        .padding(.vertical, 10)
        .background(isError ? Theme.softRed : Theme.softBlue)
        .cornerRadius(12)
        .padding(.horizontal, 16)
        .padding(.top, 8)
    }
}

@main
struct RelayHubManagerApp: App {
    @StateObject private var appState = AppState()

    var body: some Scene {
        WindowGroup {
            RootView()
                .environmentObject(appState)
        }
    }
}

struct RootView: View {
    @EnvironmentObject var appState: AppState

    var body: some View {
        Group {
            if appState.isLoggedIn {
                TabView {
                    MessagesView()
                        .tabItem { Label("短信", systemImage: "message.fill") }
                    OtpsView()
                        .tabItem { Label("取码", systemImage: "key.fill") }
                    DevicesView()
                        .tabItem { Label("设备", systemImage: "iphone.gen3") }
                    PlatformView()
                        .tabItem { Label("平台", systemImage: "server.rack") }
                }
                .accentColor(Theme.blue)
            } else {
                LoginView()
            }
        }
        .alert(item: $appState.alertItem) { item in
            Alert(title: Text(item.title), message: Text(item.message), dismissButton: .default(Text("确定")))
        }
    }
}
