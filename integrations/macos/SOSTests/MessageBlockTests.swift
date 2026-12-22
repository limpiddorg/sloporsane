import Foundation
import Testing
@testable import SOS

@Test func markdownKeepsIndentedFencesAndLiteralCode() throws {
    let blocks = MessageBlock.parse("  ## Example ##\n  ````swift extra\n    let x = 1\n  ```\n  `````\nAfter")
    try #require(blocks.count == 3)
    guard case let .prose(heading, level) = blocks[0], case let .code(code, language) = blocks[1],
          case let .prose(end, _) = blocks[2] else {
        Issue.record("Expected heading, code and prose")
        return
    }
    #expect(level == 2 && String(heading.characters) == "Example")
    #expect(language == "swift" && code == "  let x = 1\n```")
    #expect(String(end.characters) == "After")
}

@Test func markdownAllowsOnlyPublicWebLinkSchemesWithoutCredentials() {
    let text = "[docs](https://example.com/guide) [local](file:///tmp/test) [relative](README.md) " +
        "[credentials](https://user@example.com/path) ![image](https://example.com/image.jpg) `main.swift`"
    guard case let .prose(value, _) = MessageBlock.parse(text).first else {
        Issue.record("Expected a Markdown paragraph")
        return
    }
    #expect(value.runs.compactMap { $0.link?.absoluteString } == ["https://example.com/guide"])
    #expect(value.runs.allSatisfy { $0.imageURL == nil })
    #expect(value.runs.contains { $0.inlinePresentationIntent?.contains(.code) == true })
}

@Test func markdownTablesUseSafeInlineContentAndColumnAlignment() throws {
    let text = #"""
    Before
    | Tool | Result | Count |
    | :--- | :----: | ----: |
    | `a\|b` | **OK** | 2 |
    [docs](https://example.com) | [local](file:///tmp/test) | 3
    After
    """#
    let blocks = MessageBlock.parse(text)
    try #require(blocks.count == 3)
    guard case let .prose(before, _) = blocks[0], case let .table(table) = blocks[1],
          case let .prose(after, _) = blocks[2] else {
        Issue.record("Expected a table between paragraphs")
        return
    }
    #expect(String(before.characters) == "Before" && String(after.characters) == "After")
    #expect(table.columns == [.leading, .center, .trailing])
    try #require(table.rows.map(\.count) == [3, 3, 3])
    #expect(String(table.rows[1][0].characters) == "a|b")
    #expect(table.rows[1][0].inlinePresentationIntent?.contains(.code) == true)
    #expect(table.rows[1][1].inlinePresentationIntent?.contains(.stronglyEmphasized) == true)
    #expect(table.rows[2][0].link?.absoluteString == "https://example.com")
    #expect(table.rows[2][1].link == nil)
}

@Test func markdownTablesPreserveEmptyCellsAndDoNotConsumeInvalidRows() throws {
    let blocks = MessageBlock.parse("A | B\n--- | ---\n| | 2 |\n1 | 2 | 3")
    try #require(blocks.count == 2)
    guard case let .table(table) = blocks[0], case let .prose(extra, _) = blocks[1] else {
        Issue.record("Expected a simple table and a literal malformed row")
        return
    }
    #expect(table.rows.map { $0.map { String($0.characters) } } == [["A", "B"], ["", "2"]])
    #expect(String(extra.characters) == "1 | 2 | 3")
}

@Test func markdownDoesNotParsePipesInsideFencesOrUnmatchedHeaders() throws {
    let blocks = MessageBlock.parse("```txt\nA | B\n--- | ---\n```\nA | B\n--- | --- | ---")
    try #require(blocks.count == 2)
    guard case let .code(code, _) = blocks[0], case let .prose(text, _) = blocks[1] else {
        Issue.record("Unexpected Markdown table")
        return
    }
    #expect(code == "A | B\n--- | ---")
    #expect(String(text.characters) == "A | B\n--- | --- | ---")
}
