#include <daemon/flows/flow_store.hpp>
#include <daemon/navigators/navigator_store.hpp>
#include <gtest/gtest.h>
#include <cstdlib>

namespace {
using nlohmann::json;
namespace fs = std::filesystem;
const std::string ROOT = "/project", OTHER = "/other";

json save(const std::string& name = "Captain") {
    return {{"type", "navigator.save"}, {"name", name}, {"prompt", "Review the changes"},
        {"flowIds", json::array()}, {"conavigatorIds", json::array()}};
}

json flow() {
    json node = {{"id", "audit"}, {"name", "Audit"}, {"icon", "book"}, {"color", "blue"}, {"instructions", "Audit"},
        {"mode", "slop"}, {"criterion", "All checks pass"}, {"onSuccess", "Explain findings"}, {"onFailure", "Report blockers"},
        {"notify", true}, {"notifySuccess", true}, {"notifyFailure", true}, {"policy", "all"}, {"minimum", 1}, {"rules", json::array()}};
    return {{"id", ""}, {"name", "Audit"}, {"stages", json::array({json::array({node})})}};
}

class NavigatorStoreTest : public testing::Test {
protected:
    fs::path directory;
    void SetUp() override {
        auto pattern = (fs::current_path() / "navigators-XXXXXX").string();
        ASSERT_NE(mkdtemp(pattern.data()), nullptr);
        directory = pattern;
    }
    void TearDown() override { std::error_code ignored; fs::remove_all(directory, ignored); }
};

TEST_F(NavigatorStoreTest, SnapshotsDefinitionsByContentAndPreservesTurnHistoryAfterDeletion) {
    FlowStore flows(directory);
    auto definition = flow();
    const auto flowId = flows.save(ROOT, definition);
    definition["id"] = flowId;
    auto create = save();
    create["flowIds"] = {flowId};
    std::string id;
    {
        NavigatorStore store(directory);
        id = store.apply(ROOT, create, flows);
        store.bind(ROOT, id, "voyage", "First voyage", "You");
        store.record(ROOT, "voyage", "turn-a", 1);
        auto update = create;
        update.update({{"navigatorId", id}, {"revision", 1}, {"prompt", "Only review tests"}});
        EXPECT_EQ(store.apply(ROOT, update, flows), id);
        EXPECT_THROW(store.apply(ROOT, update, flows), std::invalid_argument);
        update["revision"] = 2;
        store.apply(ROOT, update, flows); // Identical save is not a revision.
        EXPECT_EQ(store.state(ROOT, flows).at("navigators").at(0).at("revision"), 2);
        store.record(ROOT, "voyage", "retracted", 2);
        store.retract("voyage", "retracted");
        store.retract("another-voyage", "turn-a");

        // A notification edit changes the etag but not FlowStore's execution version.
        definition["stages"][0][0]["notifySuccess"] = false;
        flows.save(ROOT, definition);
        const auto refreshed = store.state(ROOT, flows).at("navigators").at(0);
        ASSERT_EQ(refreshed.at("revision"), 3);
        EXPECT_EQ(refreshed.at("revisions").back().at("flows").at(0).at("definition"), flows.definition(ROOT, flowId).at("flow"));
        store.record(ROOT, "voyage", "turn-b", 3);
        flows.deleteFlow(ROOT, flowId);
    }
    NavigatorStore restored(directory);
    const auto state = restored.state(ROOT, flows);
    EXPECT_TRUE(state.at("flows").empty());
    const auto& navigator = state.at("navigators").at(0);
    EXPECT_EQ(navigator.at("id"), id);
    EXPECT_TRUE(navigator.at("flowIds").empty());
    const auto& revisions = navigator.at("revisions");
    ASSERT_EQ(revisions.size(), 4u);
    EXPECT_EQ(revisions.at(0).at("prompt"), "Review the changes");
    EXPECT_EQ(revisions.at(3).at("prompt"), "Only review tests");
    EXPECT_EQ(revisions.at(3).at("name"), "Captain");
    EXPECT_EQ(revisions.at(0).at("flows"), revisions.at(1).at("flows"));
    EXPECT_TRUE(revisions.at(0).at("flows").at(0).at("definition").at("stages").at(0).at(0).at("notifySuccess").get<bool>());
    EXPECT_TRUE(revisions.at(3).at("flows").empty());
    EXPECT_EQ(navigator.at("voyages").at(0).at("turns"), json::parse(R"([{"anchor":"turn-a","revision":1},{"anchor":"turn-b","revision":3}])"));
    EXPECT_EQ(restored.state(ROOT, flows), state);
    const auto path = directory / "navigators.sqlite";
    EXPECT_EQ(fs::status(path).permissions(), fs::perms::owner_read | fs::perms::owner_write);
    SessionDatabase db(path, true);
    SessionDatabase::Statement counts(db, "SELECT count(name),count(prompt),count(peers),"
        "(SELECT count(*) FROM links),(SELECT count(*) FROM definitions) FROM revisions");
    ASSERT_TRUE(counts.step());
    EXPECT_EQ(counts.integer(0), 1);
    EXPECT_EQ(counts.integer(1), 2);
    EXPECT_EQ(counts.integer(2), 1);
    EXPECT_EQ(counts.integer(3), 2);
    EXPECT_EQ(counts.integer(4), 2);
}

TEST_F(NavigatorStoreTest, StoresOnlyChangedFieldsAndFlowPositions) {
    FlowStore flows(directory);
    NavigatorStore store(directory);
    const auto peer = store.apply(ROOT, save("Peer"), flows);
    const auto first = flows.save(ROOT, flow());
    auto other = flow();
    other["name"] = "Second";
    const auto second = flows.save(ROOT, other);
    auto request = save();
    request["flowIds"] = {first, second};
    request["conavigatorIds"] = {peer};
    const auto id = store.apply(ROOT, request, flows);
    request.update({{"navigatorId", id}, {"revision", 1}, {"name", "Renamed"}});
    store.apply(ROOT, request, flows);
    request["revision"] = 2;
    request["conavigatorIds"] = json::array();
    store.apply(ROOT, request, flows);
    other.update({{"id", second}, {"name", "Changed"}});
    flows.save(ROOT, other);
    const auto nav = store.state(ROOT, flows).at("navigators").at(1);
    ASSERT_EQ(nav.at("revision"), 4);
    EXPECT_EQ(nav.at("name"), "Renamed");
    EXPECT_TRUE(nav.at("conavigatorIds").empty());
    const auto& revisions = nav.at("revisions");
    EXPECT_EQ(revisions.at(0).at("name"), "Captain");
    EXPECT_EQ(revisions.at(1).at("conavigatorIds").at(0), peer);
    EXPECT_TRUE(revisions.at(2).at("conavigatorIds").empty());
    EXPECT_EQ(revisions.at(2).at("flows").at(1).at("name"), "Second");
    EXPECT_EQ(revisions.at(3).at("flows").at(1).at("name"), "Changed");
    SessionDatabase db(directory / "navigators.sqlite", true);
    SessionDatabase::Statement counts(db, "SELECT count(name),count(prompt),count(peers),"
        "(SELECT count(*) FROM links WHERE flow=?1),(SELECT count(*) FROM links WHERE flow=?2) "
        "FROM revisions WHERE navigator=?3");
    counts.bind(1, first);
    counts.bind(2, second);
    counts.bind(3, id);
    ASSERT_TRUE(counts.step());
    EXPECT_EQ(counts.integer(0), 2);
    EXPECT_EQ(counts.integer(1), 1);
    EXPECT_EQ(counts.integer(2), 2);
    EXPECT_EQ(counts.integer(3), 1);
    EXPECT_EQ(counts.integer(4), 2);
}

TEST_F(NavigatorStoreTest, SnapshotsOwnedFlowsOnlyForTheirOwnerAndPreservesScopeAfterDeletion) {
    FlowStore flows(directory);
    const auto user = flows.save(ROOT, flow());
    auto create = save();
    create["flowIds"] = {user};
    auto definition = flow();
    definition.update({{"name", "Private audit"}, {"graph", true}});
    auto& nodes = definition["stages"][0];
    auto gate = nodes[0];
    gate.update({{"id", "gate"}, {"humanValidation", true}, {"policy", "any"},
        {"instructions", ""}, {"criterion", ""}, {"onSuccess", ""}, {"onFailure", ""},
        {"rules", {{{"agentId", "audit"}, {"event", "success"}, {"count", 1}, {"match", ""}, {"required", false}}}}});
    nodes.push_back(gate);
    gate.update({{"id", "disabled"}, {"humanValidationEnabled", false}});
    nodes.push_back(gate);
    std::string id;
    json original;
    {
        NavigatorStore store(directory);
        id = store.apply(ROOT, create, flows);
        const auto peer = store.apply(ROOT, save("Peer"), flows);
        const auto owned = flows.save(ROOT, definition, {}, id);
        const auto state = store.state(ROOT, flows);
        const auto& catalog = state.at("flows");
        ASSERT_EQ(catalog.size(), 2u);
        EXPECT_FALSE(catalog[0].contains("navigatorId"));
        EXPECT_FALSE(catalog[0].contains("humanValidationCount"));
        EXPECT_EQ(catalog[1].at("navigatorId"), id);
        EXPECT_EQ(catalog[1].at("humanValidationCount"), 1);
        const auto& owner = state.at("navigators")[0];
        EXPECT_EQ(owner.at("flowIds"), json::array({user}));
        EXPECT_EQ(owner.at("revision"), 2);
        EXPECT_EQ(owner.at("revisions")[0].at("flows").size(), 1u);
        original = owner.at("revisions").back().at("flows");
        ASSERT_EQ(original.size(), 2u);
        EXPECT_FALSE(original[0].contains("navigatorId"));
        EXPECT_EQ(original[1].at("navigatorId"), id);
        EXPECT_EQ(original[1].at("definition"), flows.definition(ROOT, owned).at("flow"));
        EXPECT_TRUE(state.at("navigators")[1].at("revisions").back().at("flows").empty());

        auto edit = create;
        edit.update({{"navigatorId", id}, {"revision", 2}});
        store.apply(ROOT, edit, flows);
        edit["flowIds"] = {owned};
        EXPECT_THROW(store.apply(ROOT, edit, flows), std::invalid_argument);
        edit.update({{"navigatorId", peer}, {"revision", 1}});
        EXPECT_THROW(store.apply(ROOT, edit, flows), std::invalid_argument);
        EXPECT_THROW(store.linkFlow(ROOT, id, owned, flows), std::invalid_argument);
        EXPECT_THROW(store.linkFlow(ROOT, peer, owned, flows), std::invalid_argument);
        EXPECT_EQ(store.state(ROOT, flows), state);

        definition["id"] = owned;
        nodes[1]["humanValidationEnabled"] = false;
        flows.save(ROOT, definition);
        const auto changed = store.state(ROOT, flows);
        EXPECT_EQ(changed.at("flows")[1].at("humanValidationCount"), 0);
        EXPECT_EQ(changed.at("navigators")[0].at("revision"), 3);
        flows.deleteFlow(ROOT, owned);
    }
    const auto owner = NavigatorStore(directory).state(ROOT, flows).at("navigators")[0];
    EXPECT_EQ(owner.at("flowIds"), json::array({user}));
    const auto& revisions = owner.at("revisions");
    ASSERT_EQ(revisions.size(), 4u);
    EXPECT_EQ(revisions[1].at("flows"), original);
    EXPECT_EQ(revisions[2].at("flows")[1].at("navigatorId"), id);
    EXPECT_EQ(revisions[3].at("flows"), revisions[0].at("flows"));
}

TEST_F(NavigatorStoreTest, LinksUserFlowsOnceWithoutReplacingSettingsOrOlderLinks) {
    FlowStore flows(directory);
    const auto first = flows.save(ROOT, flow());
    const auto second = flows.save(ROOT, flow());
    const auto foreign = flows.save(OTHER, flow());
    std::string id, peer;
    auto create = save("Reviewer");
    {
        NavigatorStore store(directory);
        peer = store.apply(ROOT, save("Peer"), flows);
        create.update({{"flowIds", {second}}, {"conavigatorIds", {peer}}, {"prompt", "Review tests"}});
        id = store.apply(ROOT, create, flows);
    }
    // Version 1 had no scope column. Its links remain user links.
    SessionDatabase(directory / "navigators.sqlite").execute("ALTER TABLE links DROP COLUMN owned; PRAGMA user_version=1;");
    NavigatorStore store(directory);
    const auto owned = flows.save(ROOT, flow(), {}, id);
    store.linkFlow(ROOT, id, first, flows);
    store.linkFlow(ROOT, id, first, flows);
    EXPECT_THROW(store.linkFlow(OTHER, id, foreign, flows), std::invalid_argument);
    EXPECT_THROW(store.linkFlow(ROOT, id, foreign, flows), std::invalid_argument);
    create.update({{"navigatorId", id}, {"revision", 1}});
    EXPECT_THROW(store.apply(ROOT, create, flows), std::invalid_argument);
    const auto nav = store.state(ROOT, flows).at("navigators")[1];
    EXPECT_EQ(nav.at("revision"), 2);
    EXPECT_EQ(nav.at("name"), "Reviewer");
    EXPECT_EQ(nav.at("prompt"), "Review tests");
    EXPECT_EQ(nav.at("conavigatorIds"), json::array({peer}));
    EXPECT_EQ(nav.at("flowIds"), json::array({second, first}));
    const auto& links = nav.at("revisions").back().at("flows");
    ASSERT_EQ(links.size(), 3u);
    EXPECT_EQ(links[0].at("id"), second);
    EXPECT_EQ(links[1].at("id"), first);
    EXPECT_EQ(links[2].at("id"), owned);
    EXPECT_EQ(links[2].at("navigatorId"), id);
}

TEST_F(NavigatorStoreTest, RejectsInvalidAndCrossWorkspaceReferencesWithoutPartialWrites) {
    FlowStore flows(directory);
    NavigatorStore store(directory);
    const auto id = store.apply(ROOT, save(), flows);
    const auto foreign = store.apply(OTHER, save(), flows);
    const auto otherFlow = flows.save(OTHER, flow());
    store.bind(ROOT, id, "here", "Here", "You");
    store.bind(OTHER, foreign, "there", "There", "You");
    EXPECT_EQ(store.owner(ROOT, "here"), id);
    EXPECT_TRUE(store.owner(ROOT, "there").empty());
    EXPECT_EQ(store.workspaceFor("there"), OTHER);
    EXPECT_THROW(store.bind(ROOT, foreign, "new", "Test", "You"), std::invalid_argument);
    EXPECT_THROW(store.bind(ROOT, id, "there", "Test", "You"), std::invalid_argument);
    EXPECT_THROW(store.record(ROOT, "there", "a", 1), std::invalid_argument);
    EXPECT_THROW(store.record(ROOT, "here", "a", 2), std::invalid_argument);
    EXPECT_THROW(store.exchange(ROOT, "here", "there", "Hello"), std::invalid_argument);
    const auto before = store.state(ROOT, flows);
    auto request = save();
    request["flowIds"] = {otherFlow};
    EXPECT_THROW(store.apply(ROOT, request, flows), std::invalid_argument);
    request["flowIds"] = json::array();
    request["conavigatorIds"] = {foreign};
    EXPECT_THROW(store.apply(ROOT, request, flows), std::invalid_argument);
    request["conavigatorIds"] = {id, id};
    EXPECT_THROW(store.apply(ROOT, request, flows), std::invalid_argument);
    request.update({{"navigatorId", id}, {"revision", 1}, {"conavigatorIds", {id}}});
    EXPECT_THROW(store.apply(ROOT, request, flows), std::invalid_argument);
    request["conavigatorIds"] = json::array();
    request["prompt"] = std::string(32769, 'x');
    EXPECT_THROW(store.apply(ROOT, request, flows), std::invalid_argument);
    request["prompt"] = "Test";
    request["revision"] = 1.5;
    EXPECT_THROW(store.apply(ROOT, request, flows), std::invalid_argument);
    request["revision"] = 1;
    EXPECT_THROW(store.apply(OTHER, request, flows), std::invalid_argument);
    EXPECT_EQ(store.state(ROOT, flows), before);
}

TEST_F(NavigatorStoreTest, ScopesNotesAndProjectsOnlyExplicitExchangeMessagesOnBothSides) {
    FlowStore flows(directory);
    NavigatorStore store(directory);
    const auto peer = store.apply(ROOT, save("Peer"), flows);
    auto create = save();
    create["conavigatorIds"] = {peer};
    const auto id = store.apply(ROOT, create, flows);
    store.bind(ROOT, id, "a", "First", "You");
    store.bind(ROOT, peer, "b", "Second", "Captain");
    store.renameVoyage("a", "Migration review");
    EXPECT_THROW(store.apply(ROOT, {{"type", "navigator.note"}, {"navigatorId", id}, {"text", "password=example"}}, flows),
        std::invalid_argument);
    json note = {{"type", "navigator.note"}, {"navigatorId", id}, {"text", "General"}};
    store.apply(ROOT, note, flows);
    note.update({{"sessionId", "a"}, {"text", "Private"}});
    store.apply(ROOT, note, flows);
    note["sessionId"] = "b";
    EXPECT_THROW(store.apply(ROOT, note, flows), std::invalid_argument);
    EXPECT_THROW(store.exchange(ROOT, "b", "a", "Unlinked"), std::invalid_argument);
    store.exchange(ROOT, "a", "b", "Question");
    auto reverse = save("Peer");
    reverse.update({{"navigatorId", peer}, {"revision", 1}, {"conavigatorIds", {id}}});
    store.apply(ROOT, reverse, flows);
    store.exchange(ROOT, "b", "a", "Answer");
    const auto navs = store.state(ROOT, flows).at("navigators");
    const auto& first = navs.at(1).at("voyages").at(0);
    const auto& second = navs.at(0).at("voyages").at(0);
    EXPECT_EQ(first.at("title"), "Migration review");
    EXPECT_EQ(navs.at(1).at("revision"), 1);
    EXPECT_EQ(navs.at(1).at("memories").at(0).at("text"), "General");
    EXPECT_EQ(first.at("memories").at(0).at("text"), "Private");
    EXPECT_TRUE(second.at("memories").empty());
    const auto& sent = first.at("exchanges").at(0);
    const auto& received = second.at("exchanges").at(0);
    EXPECT_EQ(sent.at("sessionId"), "b");
    EXPECT_EQ(received.at("sessionId"), "a");
    EXPECT_EQ(sent.at("messages"), received.at("messages"));
    ASSERT_EQ(sent.at("messages").size(), 2u);
    EXPECT_EQ(sent.at("messages").at(0).at("navigatorId"), id);
    EXPECT_EQ(sent.at("messages").at(1).at("text"), "Answer");
    note["id"] = first.at("memories").at(0).at("id");
    note.erase("sessionId");
    EXPECT_THROW(store.apply(ROOT, note, flows), std::invalid_argument);
    note.update({{"sessionId", "a"}, {"text", "Edited"}});
    store.apply(ROOT, note, flows);
    note["text"] = "";
    store.apply(ROOT, note, flows);
    EXPECT_THROW(store.apply(ROOT, note, flows), std::invalid_argument);
    store.eraseVoyage("a");
    const auto latest = store.state(ROOT, flows).at("navigators");
    EXPECT_TRUE(latest.at(1).at("voyages").empty());
    EXPECT_TRUE(latest.at(0).at("voyages").at(0).at("exchanges").empty());
    EXPECT_EQ(latest.at(1).at("memories").size(), 1u);
}

TEST_F(NavigatorStoreTest, CoalescesMissedIntervalsAndRetainsHistoricalListenerMembership) {
    FlowStore flows(directory);
    NavigatorStore store(directory);
    const auto peer = store.apply(ROOT, save("Peer"), flows);
    auto create = save();
    create["conavigatorIds"] = {peer};
    const auto id = store.apply(ROOT, create, flows);
    store.bind(ROOT, peer, "b", "Second", "You");
    store.bind(ROOT, id, "a", "First", "You");
    json request = {{"type", "navigator.listen"}, {"navigatorId", id}, {"revision", 1},
        {"listener", {{"kind", "interval"}, {"name", "Watch"}, {"text", "Review"}, {"minutes", 0}}}};
    EXPECT_THROW(store.apply(ROOT, request, flows), std::invalid_argument);
    request["listener"]["minutes"] = 1;
    request["listener"]["targetSessionId"] = "unknown";
    EXPECT_THROW(store.apply(ROOT, request, flows), std::invalid_argument);
    request["listener"]["targetSessionId"] = "a";
    store.apply(ROOT, request, flows);
    const auto timer = store.state(ROOT, flows).at("navigators").at(1).at("listeners").at(0);
    const auto deadline = store.nextDeadline().value();
    EXPECT_TRUE(store.due(deadline - 1).empty());
    const auto due = store.due(deadline + 121000);
    ASSERT_EQ(due.size(), 1u);
    EXPECT_EQ(due.front().first, ROOT);
    EXPECT_EQ(due.front().second, timer.at("id").get<std::string>());
    EXPECT_TRUE(store.due(deadline + 121000).empty());
    EXPECT_EQ(NavigatorStore(directory).nextDeadline(), deadline + 180000);
    store.apply(ROOT, {{"type", "navigator.unlisten"}, {"navigatorId", id}, {"revision", 2}, {"id", timer.at("id")}}, flows);
    EXPECT_FALSE(store.nextDeadline());
    request["revision"] = 3;
    request["listener"] = {{"kind", "voyage"}, {"name", "After"}, {"sourceSessionId", "a"}, {"text", "Summarize"}};
    EXPECT_THROW(store.apply(ROOT, request, flows), std::invalid_argument);
    request["listener"]["sourceSessionId"] = "b";
    request["addedBy"] = "Captain";
    store.apply(ROOT, request, flows);
    request.erase("addedBy");
    request["revision"] = 4;
    request["listener"] = {{"kind", "webhook"}, {"name", "Hook"}, {"text", "Discuss"}};
    store.apply(ROOT, request, flows);
    store.eraseVoyage("b");
    const auto nav = store.state(ROOT, flows).at("navigators").at(1);
    ASSERT_EQ(nav.at("revision"), 6);
    EXPECT_EQ(nav.at("revisions").at(1).at("listeners").at(0), timer);
    EXPECT_TRUE(nav.at("revisions").at(2).at("listeners").empty());
    EXPECT_EQ(nav.at("revisions").at(4).at("listeners").size(), 2u);
    EXPECT_EQ(nav.at("revisions").at(4).at("listeners").at(0).at("addedBy"), "Captain");
    ASSERT_EQ(nav.at("listeners").size(), 1u);
    EXPECT_EQ(nav.at("listeners").at(0).at("kind"), "webhook");
}
}
