import XCTest

final class LaunchTests: XCTestCase {
    @MainActor private func capture(_ app: XCUIApplication, _ name: String) {
        let image = XCTAttachment(screenshot: app.windows.firstMatch.screenshot())
        image.name = name
        image.lifetime = .keepAlways
        add(image)
    }

    @MainActor
    func testOffersFolderWithoutStartingAConversation() {
        let app = XCUIApplication()
        for appearance in ["Dark", "Light"] {
            app.launchArguments = ["-ApplePersistenceIgnoreState", "YES"]
            app.launchEnvironment["SOS_TEST_APPEARANCE"] = appearance
            app.launch()
            XCTAssertTrue(app.buttons["Open Folder…"].waitForExistence(timeout: 5))
            capture(app, "Welcome-\(appearance)")
            app.terminate()
        }
    }

    @MainActor
    func testOpenFolderURL() {
        continueAfterFailure = false
        let project = URL(filePath: #filePath).deletingLastPathComponent().deletingLastPathComponent()
        // The sandboxed UI runner can open a staged folder but cannot create one.
        let build = project.appending(path: "../../build-ai/macos").standardizedFileURL
        let home = build.appending(path: "UITestHome")
        let folder = build.appending(path: "UIFixture", directoryHint: .isDirectory)
        let socket = build.appending(path: "ui.sock")
        let app = XCUIApplication()
        app.launchArguments = ["-ApplePersistenceIgnoreState", "YES", "--socket", socket.path]
        app.launchEnvironment = ["HOME": home.path, "PATH": "/usr/bin:/bin:/usr/sbin:/sbin",
                                 "XDG_STATE_HOME": home.appending(path: "state").path,
                                 "XDG_DATA_HOME": home.appending(path: "data").path,
                                 "XDG_CONFIG_HOME": home.appending(path: "config").path,
                                 "XDG_CACHE_HOME": home.appending(path: "cache").path]
        app.open(folder)
        defer { app.terminate() }
        let disconnect = app.buttons["Disconnect"]
        guard disconnect.waitForExistence(timeout: 15) else {
            XCTFail("The folder did not connect: \(app.debugDescription)")
            return
        }
        // Check the connected app, not the runner's access to the user's Documents folder.
        XCTAssertTrue(app.staticTexts[folder.lastPathComponent].exists)
        capture(app, "Workspace")
        app.activate()
        app.typeKey("f", modifierFlags: .command)
        app.typeText("no such conversation")
        XCTAssertTrue(app.staticTexts["No matching conversations"].waitForExistence(timeout: 5))
        app.buttons["Clear Filters"].click()
        XCTAssertTrue(app.staticTexts["No conversations yet"].waitForExistence(timeout: 5))
        app.typeKey("o", modifierFlags: [.command, .shift])
        let browser = app.sheets.firstMatch
        XCTAssertTrue(browser.buttons["Sources"].waitForExistence(timeout: 15))
        XCTAssertTrue(browser.buttons["Select Folder"].exists)
        capture(app, "Folders")
        browser.buttons["Cancel"].click()
        XCTAssertTrue(browser.waitForNonExistence(timeout: 5))
        for (key, title) in [("k", "Connections"), ("e", "Environment Settings"), ("f", "Flows")] {
            app.typeKey(key, modifierFlags: [.command, .shift])
            XCTAssertTrue(browser.staticTexts[title].waitForExistence(timeout: 5), title)
            let done = browser.buttons["Done"]
            XCTAssertTrue(done.wait(for: \.isEnabled, toEqual: true, timeout: 10))
            capture(app, title)
            done.click()
            XCTAssertTrue(browser.waitForNonExistence(timeout: 5))
        }
        app.typeKey("k", modifierFlags: .command)
        let palette = app.textFields["Find a command"]
        XCTAssertTrue(palette.waitForExistence(timeout: 5))
        capture(app, "Commands")
        palette.typeText("Refresh")
        palette.typeKey(.return, modifierFlags: [])
        XCTAssertTrue(palette.waitForNonExistence(timeout: 5))
        app.typeKey("t", modifierFlags: .command)
        XCTAssertTrue(app.tabGroups.firstMatch.waitForExistence(timeout: 5), app.debugDescription)
        app.typeKey("n", modifierFlags: [.command, .shift])
        let editor = app.textViews["Message"]
        XCTAssertTrue(editor.waitForExistence(timeout: 10), app.debugDescription)
        let send = app.buttons["Send"]
        XCTAssertTrue(send.waitForExistence(timeout: 5))
        XCTAssertFalse(send.isEnabled)
        editor.click()
        editor.typeText("Draft for this tab")
        XCTAssertTrue(send.wait(for: \.isEnabled, toEqual: true, timeout: 5))
        capture(app, "Conversation")
        XCTAssertTrue(app.windows.firstMatch.frame.contains(send.frame), "Send should stay inside the window")
        XCTAssertTrue(app.windows.firstMatch.frame.contains(editor.frame), "The draft should stay inside the window")
        app.typeKey("w", modifierFlags: .command)
        XCTAssertTrue(disconnect.waitForExistence(timeout: 5))
        disconnect.click()
        XCTAssertTrue(app.staticTexts["Open a workspace"].waitForExistence(timeout: 5))
    }
}
