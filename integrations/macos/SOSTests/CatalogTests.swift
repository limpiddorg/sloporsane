import Foundation
import Testing
@testable import SOS

@Test func onlyReuseMatchingCatalogVersions() throws {
    func event(_ fields: String) throws -> CatalogEvent {
        try JSONDecoder().decode(CatalogEvent.self, from: Data(fields.utf8))
    }
    var snapshot = CatalogSnapshot()
    func apply(_ event: CatalogEvent) -> Bool { snapshot.apply(event) }
    let full = try event(#"{"type":"session.listed","catalogVersion":"one","sessions":[{"id":"a","title":"A","updatedAt":1,"workspace":"/work","unseenCompletion":true}]}"#)
    let unchanged = try event(#"{"type":"session.listed","catalogVersion":"one","unchanged":true,"activity":{"a":{"working":true}}}"#)
    #expect(!apply(unchanged))
    #expect(apply(full))
    #expect(apply(unchanged))
    #expect(snapshot.sessions.first?.unseenCompletion == true)
    #expect(snapshot.activity["a"]?.working == true)
    let watching = try event(#"{"type":"sessions.changed","activity":{"a":{"working":true}},"attention":{"a":{"agents":3,"elapsedMs":5000,"reviewStep":0,"eventId":"decision"}}}"#)
    #expect(apply(watching))
    #expect(snapshot.attention["a"]?.agents == 3)
    #expect(snapshot.attention["a"]?.reviewStep == 0)
    #expect(snapshot.attention["a"]?.startedAt != nil)
    #expect(snapshot.sessions.first?.unseenCompletion == true)
    let update = try event(#"{"type":"sessions.changed","activity":{},"attention":{},"catalogChanged":false,"flowRevision":7}"#)
    #expect(apply(update))
    #expect(snapshot.attention.isEmpty)
    #expect(snapshot.activity.isEmpty && snapshot.version == "one" && snapshot.flowRevision == 7)
    let invalidated = try event(#"{"type":"sessions.changed","catalogChanged":true,"catalogVersion":"two"}"#)
    #expect(!apply(invalidated))
    #expect(snapshot.version == nil)
    #expect(apply(full))
    let noToken = try event(#"{"type":"sessions.changed","sessions":[]}"#)
    #expect(apply(noToken))
    #expect(snapshot.sessions.isEmpty && snapshot.version == nil)
}
