#include <daemon/flows/flow_store.hpp>
#include <daemon/navigators/navigator_store.hpp>
#include <daemon/session/session_registry.hpp>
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

TEST_F(NavigatorStoreTest, DeletionKeepsHistoryAndFlowsReadableAfterRestartAndBlocksMutations) {
    std::string id, owned, user;
    auto create = save();
    json before;
    {
        NavigatorStore store(directory);
        FlowStore flows(directory, {}, [&](const std::string& owner) { return store.isDeleted(owner); });
        user = flows.save(ROOT, flow());
        create["flowIds"] = {user};
        id = store.apply(ROOT, create, flows);
        owned = flows.save(ROOT, flow(), {}, id);
        store.bind(ROOT, id, "s", "Global", "You", "session");
        store.bind(ROOT, id, "v", "Voyage", "You");
        store.record(ROOT, "v", "turn", 1);
        store.apply(ROOT, {{"type", "navigator.note"}, {"navigatorId", id}, {"text", "Remember"}}, flows);
        store.log(ROOT, id, {{"source", "Session"}, {"action", "Created voyage"}, {"text", "Check tests"},
            {"sessionId", "s"}, {"voyageId", "v"}});
        store.log(ROOT, id, {{"source", "Voyage"}, {"action", "Completed"}, {"voyageId", "v"}, {"text", ""}});
        before = store.state(ROOT, flows);
        ASSERT_EQ(before.at("navigators")[0].at("revision"), 2);
        EXPECT_FALSE(before.at("navigators")[0].contains("deleted"));
    }
    SessionDatabase(directory / "navigators.sqlite").execute(R"(
        ALTER TABLE voyages DROP COLUMN pause_reason;
        ALTER TABLE navigators DROP COLUMN deleted;
        PRAGMA user_version=4;
    )");
    json remove{{"type", "navigator.delete"}, {"navigatorId", id}};
    {
        NavigatorStore store(directory);
        FlowStore flows(directory, {}, [&](const std::string& owner) { return store.isDeleted(owner); });
        EXPECT_FALSE(store.isDeleted(id));
        EXPECT_THROW(store.apply(ROOT, remove, flows), std::invalid_argument);
        remove["revision"] = 1;
        EXPECT_THROW(store.apply(ROOT, remove, flows), std::invalid_argument);
        remove["revision"] = 2;
        EXPECT_THROW(store.apply(OTHER, remove, flows), std::invalid_argument);
        EXPECT_EQ(store.state(ROOT, flows), before);
        EXPECT_EQ(store.apply(ROOT, remove, flows), id);
    }
    NavigatorStore restored(directory);
    FlowStore flows(directory, {}, [&](const std::string& owner) { return restored.isDeleted(owner); });
    EXPECT_TRUE(restored.isDeleted(id));
    EXPECT_EQ(restored.owner(ROOT, "v"), id);
    EXPECT_EQ(restored.owner(ROOT, "s"), id);
    EXPECT_EQ(flows.navigatorId(ROOT, owned), id);
    const auto after = restored.state(ROOT, flows);
    ASSERT_EQ(after.at("flows").size(), 1u);
    EXPECT_EQ(after.at("flows").at(0).at("id"), user);
    const auto& archived = after.at("navigators").at(0);
    const auto& original = before.at("navigators").at(0);
    EXPECT_EQ(archived.at("deleted"), true);
    EXPECT_EQ(archived.at("revision"), 3);
    for (const auto* key : {"id", "name", "prompt", "flowIds", "sessions", "voyages", "memories", "logbook"})
        EXPECT_EQ(archived.at(key), original.at(key)) << key;
    auto revisions = archived.at("revisions");
    ASSERT_EQ(revisions.size(), 3u);
    EXPECT_EQ(revisions.back().at("flows"), original.at("revisions").back().at("flows"));
    revisions.erase(revisions.end() - 1);
    EXPECT_EQ(revisions, original.at("revisions"));
    remove["revision"] = 3;
    EXPECT_THROW(restored.apply(ROOT, remove, flows), std::invalid_argument);
    create.update({{"navigatorId", id}, {"revision", 3}});
    EXPECT_THROW(restored.apply(ROOT, create, flows), std::invalid_argument);
    EXPECT_THROW(restored.apply(ROOT, {{"type", "navigator.note"}, {"navigatorId", id}, {"text", "Edit"}}, flows), std::invalid_argument);
    EXPECT_THROW(restored.bind(ROOT, id, "new", "New", "You"), std::invalid_argument);
    EXPECT_THROW(restored.bindNavigation(ROOT, "v", "worker"), std::invalid_argument);
    EXPECT_THROW(restored.record(ROOT, "v", "new", 2), std::invalid_argument);
    EXPECT_THROW(restored.linkFlow(ROOT, id, user, flows), std::invalid_argument);
    auto edit = flow();
    edit.update({{"id", user}, {"name", "Revised"}});
    flows.save(ROOT, edit);
    EXPECT_EQ(restored.state(ROOT, flows).at("navigators").at(0), archived);
    flows.deleteFlow(ROOT, user);
    EXPECT_EQ(restored.state(ROOT, flows).at("navigators").at(0), archived);
}

TEST_F(NavigatorStoreTest, DeletionDisablesTriggersAndUnlinksIncomingPeersWithoutLosingExchanges) {
    NavigatorStore store(directory);
    FlowStore flows(directory, {}, [&](const std::string& owner) { return store.isDeleted(owner); });
    const auto peer = store.apply(ROOT, save("Peer"), flows);
    auto create = save();
    create["conavigatorIds"] = {peer};
    const auto id = store.apply(ROOT, create, flows);
    store.bind(ROOT, id, "v", "Voyage", "You");
    store.bind(ROOT, peer, "p", "Other", "You");
    auto link = save("Peer");
    link.update({{"navigatorId", peer}, {"revision", 1}, {"conavigatorIds", {id}}});
    store.apply(ROOT, link, flows);
    store.exchange(ROOT, "p", "v", "Question");
    store.apply(ROOT, {{"type", "navigator.listen"}, {"navigatorId", peer}, {"revision", 2},
        {"listener", {{"kind", "voyage"}, {"sourceSessionId", "v"}, {"name", "After"}, {"text", "Review"}}}}, flows);
    store.apply(ROOT, {{"type", "navigator.listen"}, {"navigatorId", peer}, {"revision", 3},
        {"listener", {{"kind", "webhook"}, {"name", "Other hook"}, {"text", "Other work"}}}}, flows);
    store.apply(ROOT, {{"type", "navigator.listen"}, {"navigatorId", id}, {"revision", 1},
        {"listener", {{"kind", "interval"}, {"minutes", 1}, {"name", "Timer"}, {"text", "Review"}}}}, flows);
    store.apply(ROOT, {{"type", "navigator.listen"}, {"navigatorId", id}, {"revision", 2},
        {"listener", {{"kind", "webhook"}, {"name", "Hook"}, {"text", "Review"}}}}, flows);
    const auto deadline = store.nextDeadline().value();
    const auto before = store.state(ROOT, flows).at("navigators");
    store.apply(ROOT, {{"type", "navigator.delete"}, {"navigatorId", id}, {"revision", 3}}, flows);
    EXPECT_FALSE(store.nextDeadline());
    EXPECT_TRUE(store.due(deadline).empty());
    const auto after = store.state(ROOT, flows).at("navigators");
    ASSERT_EQ(after.size(), 2u);
    EXPECT_FALSE(after[0].contains("deleted"));
    EXPECT_EQ(after[0].at("revision"), 5);
    EXPECT_EQ(after[0].at("listeners"), json::array({before[0].at("listeners").at(1)}));
    EXPECT_TRUE(after[1].at("listeners").empty());
    for (const auto i : {0, 1}) {
        EXPECT_TRUE(after[i].at("conavigatorIds").empty());
        EXPECT_EQ(after[i].at("voyages"), before[i].at("voyages"));
        EXPECT_EQ(after[i].at("revisions").at(before[i].at("revisions").size() - 1), before[i].at("revisions").back());
    }
    EXPECT_THROW(store.exchange(ROOT, "v", "p", "Message"), std::invalid_argument);
    EXPECT_THROW(store.exchange(ROOT, "p", "v", "Message"), std::invalid_argument);
    link["revision"] = 4;
    EXPECT_THROW(store.apply(ROOT, link, flows), std::invalid_argument);
    link["revision"] = 5;
    EXPECT_THROW(store.apply(ROOT, link, flows), std::invalid_argument);
    EXPECT_EQ(store.state(ROOT, flows).at("navigators"), after);
}

void restoreVersionThreeSchema(const fs::path& directory) {
    SessionDatabase(directory / "navigators.sqlite").execute(R"(
        ALTER TABLE navigators DROP COLUMN deleted;
        DROP TABLE logbook;
        DROP TABLE subscriptions;
        DROP INDEX conversation_order;
        ALTER TABLE voyages DROP COLUMN kind;
        ALTER TABLE voyages DROP COLUMN pause_reason;
        ALTER TABLE voyages DROP COLUMN status;
        PRAGMA user_version=3;
    )");
}

void restoreVersionTwoSchema(const fs::path& directory) {
    restoreVersionThreeSchema(directory);
    SessionDatabase(directory / "navigators.sqlite").execute(R"(
        DROP INDEX navigation_sessions;
        ALTER TABLE voyages DROP COLUMN navigation;
        ALTER TABLE turns RENAME TO journal_turns;
        CREATE TABLE turns(navigator TEXT NOT NULL, session TEXT NOT NULL, anchor TEXT NOT NULL, revision INTEGER NOT NULL,
            PRIMARY KEY(session,anchor), FOREIGN KEY(navigator,session) REFERENCES voyages(navigator,session) ON DELETE CASCADE,
            FOREIGN KEY(navigator,revision) REFERENCES revisions);
        INSERT INTO turns SELECT navigator,session,anchor,revision FROM journal_turns ORDER BY rowid;
        DROP TABLE journal_turns;
        PRAGMA user_version=2;
    )");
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
    restoreVersionTwoSchema(directory);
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

TEST_F(NavigatorStoreTest, BindsOneNavigationPerVoyageAndKeepsTurnRevisionsSeparate) {
    FlowStore flows(directory);
    {
        NavigatorStore store(directory);
        const auto id = store.apply(ROOT, save(), flows);
        const auto foreign = store.apply(OTHER, save(), flows);
        store.bind(ROOT, id, "voyage", "First", "You");
        store.bind(OTHER, foreign, "other", "Second", "You");
        EXPECT_TRUE(store.navigationFor("voyage").empty());
        EXPECT_TRUE(store.discussionFor("voyage").empty());
        EXPECT_FALSE(store.state(ROOT, flows).at("navigators").at(0).at("voyages").at(0).contains("navigationSessionId"));
        EXPECT_THROW(store.bindNavigation(ROOT, "unknown", "navigation"), std::invalid_argument);
        EXPECT_THROW(store.bindNavigation(ROOT, "other", "navigation"), std::invalid_argument);
        EXPECT_THROW(store.bindNavigation(ROOT, "voyage", "other"), std::invalid_argument);
        EXPECT_THROW(store.bindNavigation(ROOT, "voyage", "voyage"), std::invalid_argument);
        EXPECT_THROW(store.bindNavigation(ROOT, "voyage", ""), std::invalid_argument);
        store.bindNavigation(ROOT, "voyage", "navigation");
        EXPECT_THROW(store.bindNavigation(ROOT, "voyage", "new"), std::invalid_argument);
        EXPECT_THROW(store.bindNavigation(ROOT, "navigation", "new"), std::invalid_argument);
        EXPECT_THROW(store.bindNavigation(OTHER, "other", "navigation"), std::invalid_argument);
        EXPECT_THROW(store.bind(ROOT, id, "navigation", "Duplicate", "You"), std::invalid_argument);
        EXPECT_EQ(store.owner(ROOT, "voyage"), id);
        EXPECT_TRUE(store.owner(ROOT, "navigation").empty());
        EXPECT_THROW(store.record(OTHER, "navigation", "turn", 1), std::invalid_argument);
        EXPECT_THROW(store.record(ROOT, "navigation", "turn", 2), std::invalid_argument);
        store.record(ROOT, "voyage", "turn", 1);
        auto update = save("Updated");
        update.update({{"navigatorId", id}, {"revision", 1}});
        store.apply(ROOT, update, flows);
        store.record(ROOT, "navigation", "turn", 2);
        store.record(ROOT, "navigation", "retracted", 2);
        store.retract("navigation", "retracted");
    }
    NavigatorStore restored(directory);
    EXPECT_EQ(restored.navigationFor("voyage"), "navigation");
    EXPECT_EQ(restored.discussionFor("navigation"), "voyage");
    EXPECT_EQ(restored.workspaceFor("navigation"), ROOT);
    const auto voyages = restored.state(ROOT, flows).at("navigators").at(0).at("voyages");
    ASSERT_EQ(voyages.size(), 1u);
    EXPECT_EQ(voyages.at(0).at("navigationSessionId"), "navigation");
    EXPECT_EQ(voyages.at(0).at("turns"), json::parse(R"([{"anchor":"turn","revision":1}])"));
    EXPECT_EQ(voyages.at(0).at("navigationTurns"), json::parse(R"([{"anchor":"turn","revision":2}])"));
    restored.retract("navigation", "turn");
    const auto after = restored.state(ROOT, flows).at("navigators").at(0).at("voyages").at(0);
    EXPECT_TRUE(after.at("navigationTurns").empty());
    EXPECT_EQ(after.at("turns"), voyages.at(0).at("turns"));
}

TEST_F(NavigatorStoreTest, MigratesVersionOneDiscussionTurnsInRecordedOrder) {
    FlowStore flows(directory);
    const auto user = flows.save(ROOT, flow());
    {
        NavigatorStore store(directory);
        auto create = save();
        create["flowIds"] = {user};
        const auto id = store.apply(ROOT, create, flows);
        store.bind(ROOT, id, "voyage", "First", "You");
        store.record(ROOT, "voyage", "z", 1);
        store.record(ROOT, "voyage", "a", 1);
    }
    restoreVersionTwoSchema(directory);
    SessionDatabase(directory / "navigators.sqlite").execute(R"(
        ALTER TABLE links DROP COLUMN owned;
        PRAGMA user_version=1;
    )");
    NavigatorStore restored(directory);
    restored.bindNavigation(ROOT, "voyage", "navigation");
    restored.record(ROOT, "navigation", "z", 1);
    const auto navigator = restored.state(ROOT, flows).at("navigators").at(0);
    EXPECT_EQ(navigator.at("flowIds"), json::array({user}));
    EXPECT_EQ(navigator.at("revision"), 1);
    const auto& voyage = navigator.at("voyages").at(0);
    EXPECT_EQ(voyage.at("turns"), json::parse(R"([{"anchor":"z","revision":1},{"anchor":"a","revision":1}])"));
    EXPECT_EQ(voyage.at("navigationTurns"), json::parse(R"([{"anchor":"z","revision":1}])"));
}

TEST_F(NavigatorStoreTest, MigratesVersionTwoWithoutChangingFlowOwnershipOrTurnRevisions) {
    FlowStore flows(directory);
    json revisions;
    {
        NavigatorStore store(directory);
        const auto id = store.apply(ROOT, save(), flows);
        store.bind(ROOT, id, "voyage", "First", "You");
        flows.save(ROOT, flow(), {}, id);
        revisions = store.state(ROOT, flows).at("navigators").at(0).at("revisions");
        ASSERT_EQ(revisions.at(1).at("flows").at(0).at("navigatorId"), id);
        store.record(ROOT, "voyage", "turn", 2);
    }
    restoreVersionTwoSchema(directory);
    NavigatorStore restored(directory);
    restored.bindNavigation(ROOT, "voyage", "navigation");
    restored.record(ROOT, "navigation", "turn", 2);
    const auto navigator = restored.state(ROOT, flows).at("navigators").at(0);
    EXPECT_EQ(navigator.at("revisions"), revisions);
    EXPECT_TRUE(navigator.at("flowIds").empty());
    const auto& voyage = navigator.at("voyages").at(0);
    EXPECT_EQ(voyage.at("turns"), json::parse(R"([{"anchor":"turn","revision":2}])"));
    EXPECT_EQ(voyage.at("navigationTurns"), voyage.at("turns"));
}

TEST_F(NavigatorStoreTest, MigratesExistingVoyagesAndKeepsSeparateSessionAndRoutingJournals) {
    FlowStore flows(directory);
    std::string id;
    json original;
    {
        NavigatorStore store(directory);
        id = store.apply(ROOT, save(), flows);
        store.bind(ROOT, id, "v", "Voyage", "You");
        store.bindNavigation(ROOT, "v", "worker");
        store.record(ROOT, "v", "d", 1);
        store.record(ROOT, "worker", "n", 1);
        store.apply(ROOT, {{"type", "navigator.note"}, {"navigatorId", id}, {"text", "Global"}}, flows);
        store.apply(ROOT, {{"type", "navigator.note"}, {"navigatorId", id}, {"text", "Local"}, {"sessionId", "v"}}, flows);
        store.apply(ROOT, {{"type", "navigator.listen"}, {"navigatorId", id}, {"revision", 1},
            {"listener", {{"kind", "webhook"}, {"name", "Hook"}, {"text", "Review"}, {"targetSessionId", "v"}}}}, flows);
        original = store.state(ROOT, flows);
        // Version three retained turn history but had no lifecycle status.
        original.at("navigators")[0].at("voyages")[0].update({{"status", "paused"}, {"running", false}});
    }
    restoreVersionThreeSchema(directory);
    {
        NavigatorStore store(directory);
        EXPECT_EQ(store.state(ROOT, flows), original);
        EXPECT_EQ(store.kind("v"), "voyage");
        EXPECT_TRUE(store.kind("missing").empty());
        EXPECT_THROW(store.bind(ROOT, id, "invalid", "Bad", "You", "invalid"), std::invalid_argument);
        store.bind(ROOT, id, "s", "Global", "You", "session");
        store.bind(ROOT, id, "r", "Route", "Hook", "routing");
        for (const auto* context : {"s", "r"}) {
            EXPECT_EQ(store.owner(ROOT, context), id);
            EXPECT_EQ(store.workspaceFor(context), ROOT);
            EXPECT_THROW(store.bindNavigation(ROOT, context, "new-worker"), std::invalid_argument);
            EXPECT_THROW(store.apply(ROOT, {{"type", "navigator.note"}, {"navigatorId", id}, {"text", "Local"},
                {"sessionId", context}}, flows), std::invalid_argument);
            store.record(ROOT, context, "turn", 2);
        }
    }
    NavigatorStore restored(directory);
    EXPECT_EQ(restored.kind("s"), "session");
    EXPECT_EQ(restored.kind("r"), "routing");
    EXPECT_EQ(restored.voyageSessionIds(), (std::unordered_set<std::string>{"v", "s", "r"}));
    const auto nav = restored.state(ROOT, flows).at("navigators").at(0);
    EXPECT_EQ(nav.at("voyages"), original.at("navigators")[0].at("voyages"));
    EXPECT_EQ(nav.at("voyages")[0].at("status"), "paused");
    EXPECT_TRUE(nav.at("voyages")[0].at("sessionIds").empty());
    EXPECT_FALSE(nav.at("voyages")[0].contains("objective"));
    EXPECT_FALSE(nav.at("voyages")[0].contains("launchedAt"));
    EXPECT_EQ(nav.at("sessions").at(0).at("sessionId"), "s");
    EXPECT_EQ(nav.at("routing").at(0).at("sessionId"), "r");
    for (const auto* key : {"sessions", "routing"}) {
        ASSERT_EQ(nav.at(key).size(), 1u);
        EXPECT_TRUE(nav.at(key)[0].at("memories").empty());
        EXPECT_EQ(nav.at(key)[0].at("turns"), json::parse(R"([{"anchor":"turn","revision":2}])"));
    }
}

TEST_F(NavigatorStoreTest, KeepsVoyagesInReverseLaunchOrderAcrossUpdatesAndRestarts) {
    FlowStore flows(directory);
    {
        NavigatorStore store(directory);
        const auto id = store.apply(ROOT, save(), flows);
        store.bind(ROOT, id, "legacy", "Legacy", "You");
        store.bind(ROOT, id, "direct", "First", "You");
        store.log(ROOT, id, {{"source", "You"}, {"action", "Received message"}, {"voyageId", "direct"}, {"text", "Start"}});
        store.bind(ROOT, id, "assigned", "Second", "Session");
        store.log(ROOT, id, {{"source", "Session"}, {"action", "Created voyage"}, {"voyageId", "assigned"}, {"text", "Check"}});
        // Force a tie at launch, then make the older voyages the most recently active.
        SessionDatabase(directory / "navigators.sqlite").execute("UPDATE logbook SET at=100; UPDATE voyages SET updated=100");
        store.log(ROOT, id, {{"source", "You"}, {"action", "Received message"}, {"voyageId", "direct"}, {"text", "Continue"}});
        store.log(ROOT, id, {{"source", "Voyage"}, {"action", "Completed"}, {"voyageId", "legacy"}, {"text", ""}});
    }
    const auto voyages = NavigatorStore(directory).state(ROOT, flows).at("navigators")[0].at("voyages");
    ASSERT_EQ(voyages.size(), 3u);
    EXPECT_EQ(voyages[0].at("sessionId"), "assigned");
    EXPECT_EQ(voyages[0].at("launchedAt"), 100);
    EXPECT_EQ(voyages[1].at("sessionId"), "direct");
    EXPECT_EQ(voyages[1].at("launchedAt"), 100);
    EXPECT_EQ(voyages[1].at("objective"), "Start");
    EXPECT_GT(voyages[1].at("updatedAt"), voyages[0].at("updatedAt"));
    EXPECT_EQ(voyages[2].at("sessionId"), "legacy");
    EXPECT_FALSE(voyages[2].contains("launchedAt"));
}

TEST_F(NavigatorStoreTest, PersistsCausalLogbookAndFindsLinkedSessionsBeyondTheLatestPage) {
    FlowStore flows(directory);
    std::string id, first, linked, latest;
    json event{{"source", "You"}, {"action", "Received message"}, {"text", "Review"}, {"sessionId", "s"}, {"voyageId", ""}};
    {
        NavigatorStore store(directory);
        id = store.apply(ROOT, save(), flows);
        store.bind(ROOT, id, "v", "Voyage", "You");
        store.bind(ROOT, id, "s", "Global", "You", "session");
        store.bind(ROOT, id, "other", "Other", "You", "session");
        store.bind(ROOT, id, "r", "Route", "Hook", "routing");
        store.apply(ROOT, {{"type", "navigator.listen"}, {"navigatorId", id}, {"revision", 1},
            {"listener", {{"kind", "webhook"}, {"name", "Hook"}, {"text", "Review"}}}}, flows);
        const auto trigger = store.state(ROOT, flows).at("navigators")[0].at("listeners")[0].at("id");
        first = store.log(ROOT, id, event);
        event.update({{"action", "Created voyage"}, {"parentId", first}, {"triggerId", trigger}, {"routingId", "r"}, {"voyageId", "v"}});
        linked = store.log(ROOT, id, event);
        store.log(ROOT, id, event);
        auto other = event;
        other["sessionId"] = "other";
        other["action"] = "Waiting for input";
        store.log(ROOT, id, other);
        for (int i = 0; i < 100; ++i)
            latest = store.log(ROOT, id, {{"source", "Navigator"}, {"action", "update"}, {"text", std::to_string(i)}, {"voyageId", "v"}});
    }
    NavigatorStore restored(directory);
    const auto nav = restored.state(ROOT, flows).at("navigators")[0];
    const auto& voyage = nav.at("voyages").at(0);
    EXPECT_EQ(voyage.at("sessionIds"), json::array({"other", "s"}));
    EXPECT_EQ(voyage.at("objective"), "Review");
    EXPECT_EQ(voyage.at("status"), "paused");
    const auto& page = nav.at("logbook");
    ASSERT_EQ(page.size(), 50u);
    EXPECT_EQ(page, restored.logbook(ROOT, id));
    EXPECT_EQ(page.front().at("id"), latest);
    EXPECT_EQ(page.front().at("text"), "99");
    EXPECT_EQ(restored.lastEvent("v"), latest);
    EXPECT_EQ(restored.sessionRequest("s"), first);
    EXPECT_TRUE(restored.lastEvent("missing").empty());
    const auto next = restored.logbook(ROOT, id, page.back().at("id"));
    ASSERT_EQ(next.size(), 50u);
    EXPECT_EQ(next.front().at("text"), "49");
    const auto oldest = restored.logbook(ROOT, id, next.back().at("id"));
    ASSERT_EQ(oldest.size(), 4u);
    EXPECT_EQ(oldest[1].at("id"), restored.lastEvent("s"));
    EXPECT_EQ(oldest[0].at("id"), restored.lastEvent("r"));
    EXPECT_EQ(oldest.back().at("id"), first);
    EXPECT_FALSE(oldest.back().contains("voyageId"));
    EXPECT_FALSE(oldest.back().contains("parentId"));
    EXPECT_GT(oldest[2].at("at").get<std::int64_t>(), 0);
    EXPECT_EQ(voyage.at("launchedAt"), oldest[2].at("at"));
    event.update({{"id", linked}, {"at", oldest[2].at("at")}});
    EXPECT_EQ(oldest[2], event);
    EXPECT_TRUE(restored.logbook(ROOT, id, first).empty());
    restored.eraseVoyage("s");
    EXPECT_EQ(restored.state(ROOT, flows).at("navigators")[0].at("voyages")[0].at("sessionIds"), json::array({"other"}));
    restored.eraseVoyage("v");
    EXPECT_TRUE(restored.state(ROOT, flows).at("navigators")[0].at("voyages").empty());
    EXPECT_EQ(restored.logbook(ROOT, id, next.back().at("id")), oldest);
}

TEST_F(NavigatorStoreTest, NormalizesVoyageOutcomesWithoutRefreshingLinkedSessionActivity) {
    FlowStore flows(directory);
    NavigatorStore store(directory);
    const auto id = store.apply(ROOT, save(), flows);
    store.bind(ROOT, id, "s", "Global", "You", "session");
    store.bind(ROOT, id, "v", "Voyage", "You");
    const std::string prefix(8188, 'a');
    const auto longText = prefix + "€ continued";
    store.log(ROOT, id, {{"source", "Session"}, {"action", "Created voyage"}, {"sessionId", "s"},
        {"voyageId", "v"}, {"text", longText}});
    const std::vector<std::pair<std::string, std::string>> outcomes{{"Waiting for input", ""}, {"Waiting for you", ""},
        {"Cancelled", "interrupted"}, {"Failed", "interrupted"}, {"Stopped", "interrupted"},
        {"Awaiting validation", "validation"}, {"Paused", ""}, {"cOmPlEtEd", ""}};
    for (const auto& [action, expected] : outcomes) {
        // Make a missed activity update observable even when two writes occur in the same millisecond.
        SessionDatabase(directory / "navigators.sqlite").execute("UPDATE voyages SET updated=0");
        store.log(ROOT, id, {{"source", "Voyage"}, {"action", action}, {"voyageId", "v"}, {"text", ""}});
        const auto nav = store.state(ROOT, flows).at("navigators")[0];
        const auto& voyage = nav.at("voyages").at(0);
        const auto& result = nav.at("logbook").at(0);
        EXPECT_EQ(voyage.at("status"), action == "cOmPlEtEd" ? "completed" : "paused");
        if (expected.empty()) EXPECT_FALSE(voyage.contains("pauseReason"));
        else EXPECT_EQ(voyage.at("pauseReason"), expected);
        EXPECT_EQ(voyage.at("objective"), prefix + "...");
        EXPECT_EQ(result.at("action"), action);
        EXPECT_EQ(result.at("text"), "");
        EXPECT_EQ(result.at("voyageId"), "v");
        EXPECT_GT(result.at("at").get<std::int64_t>(), 0);
        EXPECT_EQ(voyage.at("updatedAt"), result.at("at"));
        EXPECT_EQ(nav.at("sessions")[0].at("updatedAt"), 0);
    }
}

TEST_F(NavigatorStoreTest, RestartsOnlyActiveVoyagesAsInterruptedAndKeepsCompletedVoyagesClosed) {
    FlowStore flows(directory);
    std::string id;
    json logbook;
    {
        NavigatorStore store(directory);
        id = store.apply(ROOT, save(), flows);
        for (const auto* key : {"active", "validation", "done"}) {
            store.bind(ROOT, id, key, key, "You");
            store.record(ROOT, key, "first", 1);
        }
        store.log(ROOT, id, {{"source", "Voyage"}, {"action", "Awaiting validation"}, {"voyageId", "validation"}, {"text", ""}});
        store.log(ROOT, id, {{"source", "Voyage"}, {"action", "Completed"}, {"voyageId", "done"}, {"text", ""}});
        logbook = store.logbook(ROOT, id);
    }
    NavigatorStore restored(directory);
    EXPECT_EQ(restored.logbook(ROOT, id), logbook);
    EXPECT_TRUE(restored.voyageCompleted("done"));
    EXPECT_FALSE(restored.voyageCompleted("validation"));
    EXPECT_THROW(restored.record(ROOT, "done", "second", 1), std::logic_error);
    restored.setVoyageRunning("done", true);
    restored.log(ROOT, id, {{"source", "Voyage"}, {"action", "Failed"}, {"voyageId", "done"}, {"text", ""}});
    const auto voyages = restored.state(ROOT, flows).at("navigators")[0].at("voyages");
    ASSERT_EQ(voyages.size(), 3u);
    for (const auto& voyage : voyages) {
        EXPECT_EQ(voyage.at("turns"), json::parse(R"([{"anchor":"first","revision":1}])"));
        EXPECT_EQ(voyage.at("running"), false);
        if (voyage.at("sessionId") == "done") {
            EXPECT_EQ(voyage.at("status"), "completed");
            EXPECT_FALSE(voyage.contains("pauseReason"));
        } else {
            EXPECT_EQ(voyage.at("status"), "paused");
            EXPECT_EQ(voyage.at("pauseReason"), voyage.at("sessionId") == "active" ? "interrupted" : "validation");
        }
    }
}

TEST_F(NavigatorStoreTest, ResumesAfterInputAndClearsThePreviousPauseReasonOnANewTurn) {
    FlowStore flows(directory);
    NavigatorStore store(directory);
    const auto id = store.apply(ROOT, save(), flows);
    store.bind(ROOT, id, "v", "Voyage", "You");
    auto current = [&] { return store.state(ROOT, flows).at("navigators")[0].at("voyages")[0]; };
    store.record(ROOT, "v", "first", 1);
    EXPECT_EQ(current().at("status"), "running");
    store.log(ROOT, id, {{"source", "Voyage"}, {"action", "Waiting for input"}, {"voyageId", "v"}, {"text", ""}});
    EXPECT_EQ(current().at("status"), "paused");
    store.setVoyageRunning("v", true);
    EXPECT_EQ(current().at("status"), "running");
    store.log(ROOT, id, {{"source", "Voyage"}, {"action", "Awaiting validation"}, {"voyageId", "v"}, {"text", ""}});
    EXPECT_EQ(current().at("pauseReason"), "validation");
    store.record(ROOT, "v", "second", 1);
    EXPECT_EQ(current().at("status"), "running");
    EXPECT_FALSE(current().contains("pauseReason"));
    store.retract("v", "second");
    EXPECT_EQ(current().at("pauseReason"), "interrupted");
}

TEST_F(NavigatorStoreTest, MigratesLegacyVoyageStatesWithoutReopeningCompletedWorkOrClosingRouters) {
    FlowStore flows(directory);
    {
        NavigatorStore store(directory);
        const auto id = store.apply(ROOT, save(), flows);
        for (const auto* key : {"idle", "waiting", "failed", "stopped", "completed"}) store.bind(ROOT, id, key, key, "You");
        store.bind(ROOT, id, "router", "Router", "Trigger", "routing");
        store.bind(ROOT, id, "direct", "Global", "You", "session");
    }
    SessionDatabase(directory / "navigators.sqlite").execute(R"(
        ALTER TABLE voyages DROP COLUMN pause_reason;
        UPDATE voyages SET status=session WHERE kind='voyage';
        UPDATE voyages SET status='completed' WHERE kind='session';
        PRAGMA user_version=5;
    )");
    NavigatorStore restored(directory);
    EXPECT_TRUE(restored.voyageCompleted("completed"));
    EXPECT_FALSE(restored.voyageCompleted("direct"));
    const auto nav = restored.state(ROOT, flows).at("navigators")[0];
    EXPECT_EQ(nav.at("routing").size(), 1u);
    ASSERT_EQ(nav.at("voyages").size(), 5u);
    for (const auto& voyage : nav.at("voyages")) {
        const auto& key = voyage.at("sessionId");
        EXPECT_EQ(voyage.at("status"), key == "completed" ? "completed" : "paused");
        if (key == "idle" || key == "completed") EXPECT_FALSE(voyage.contains("pauseReason"));
        else EXPECT_EQ(voyage.at("pauseReason"), "interrupted");
    }
}

TEST_F(NavigatorStoreTest, BoundsRoutingWhileKeepingActiveRoutersAddressableAndTheirHistoryIntact) {
    FlowStore flows(directory);
    NavigatorStore store(directory);
    const auto id = store.apply(ROOT, save(), flows);
    for (int i = 0; i < 51; ++i)
        store.bind(ROOT, id, "router" + std::to_string(i), "Route", "Hook", "routing");
    EXPECT_EQ(store.state(ROOT, flows).at("navigators")[0].at("routing").size(), 50u);
    const auto current = store.state(ROOT, flows, "router0").at("navigators")[0].at("routing");
    ASSERT_EQ(current.size(), 1u);
    EXPECT_EQ(current[0].at("sessionId"), "router0");
    const auto result = store.log(ROOT, id, {{"source", "Routing"}, {"action", "Completed"},
        {"routingId", "router0"}, {"text", "No action"}});
    const auto nav = store.state(ROOT, flows, "router0").at("navigators")[0];
    EXPECT_TRUE(nav.at("routing").empty());
    EXPECT_EQ(nav.at("logbook")[0].at("id"), result);
    EXPECT_EQ(store.lastEvent("router0"), result);
    EXPECT_EQ(store.kind("router0"), "routing");
}

TEST_F(NavigatorStoreTest, RejectsLogbookLinksOutsideTheOwnerAndWrongContextKinds) {
    FlowStore flows(directory);
    NavigatorStore store(directory);
    const auto id = store.apply(ROOT, save(), flows);
    const auto peer = store.apply(ROOT, save("Peer"), flows);
    store.bind(ROOT, id, "v", "Voyage", "You");
    store.bind(ROOT, peer, "s", "Global", "You", "session");
    store.apply(ROOT, {{"type", "navigator.listen"}, {"navigatorId", peer}, {"revision", 1},
        {"listener", {{"kind", "webhook"}, {"name", "Hook"}, {"text", "Review"}}}}, flows);
    const auto trigger = store.state(ROOT, flows).at("navigators")[1].at("listeners")[0].at("id");
    json event{{"source", "You"}, {"action", "start"}, {"text", "Review"}};
    const auto parent = store.log(ROOT, peer, event);
    EXPECT_THROW(store.log(OTHER, id, event), std::invalid_argument);
    EXPECT_THROW(store.logbook(OTHER, id), std::invalid_argument);
    EXPECT_THROW(store.logbook(ROOT, id, parent), std::invalid_argument);
    event["sessionId"] = "s";
    EXPECT_THROW(store.log(ROOT, id, event), std::invalid_argument);
    event["sessionId"] = "v";
    EXPECT_THROW(store.log(ROOT, id, event), std::invalid_argument);
    event.erase("sessionId");
    event["parentId"] = parent;
    EXPECT_THROW(store.log(ROOT, id, event), std::invalid_argument);
    event.erase("parentId");
    event["triggerId"] = trigger;
    EXPECT_THROW(store.log(ROOT, id, event), std::invalid_argument);
    EXPECT_TRUE(store.logbook(ROOT, id).empty());
}

TEST_F(NavigatorStoreTest, NavigationCanAttachByIdButOnlyListsAndDeletesWithItsDiscussion) {
    const std::string discussion(32, 'a'), navigation(32, 'b');
    for (const auto& id : {discussion, navigation}) {
        SessionInfo info;
        info.id = id;
        info.workspace = directory;
        fs::create_directory(directory / id);
        SessionJournal(directory / id).save({}, info);
    }
    {
        SessionRegistry registry(directory, {});
        auto& store = registry.navigators();
        const auto id = store.apply(ROOT, save(), registry.flows());
        store.bind(ROOT, id, discussion, "First", "You");
        store.bindNavigation(ROOT, discussion, navigation);
        store.record(ROOT, navigation, "turn", 1);
    }
    SessionRegistry registry(directory, {});
    const auto listed = registry.list();
    ASSERT_EQ(listed.size(), 1u);
    EXPECT_EQ(listed.front().id, discussion);
    EXPECT_EQ(registry.list(true).size(), 1u);
    EXPECT_THROW(registry.deleteSession(navigation), std::logic_error);
    auto attached = registry.claimAttachment(navigation);
    EXPECT_THROW(registry.deleteSession(discussion), std::logic_error);
    attached.reset();
    auto active = registry.load(navigation);
    EXPECT_THROW(registry.deleteSession(discussion), std::logic_error);
    EXPECT_TRUE(fs::exists(directory / discussion));
    EXPECT_EQ(registry.navigators().navigationFor(discussion), navigation);
    active.reset();
    registry.deleteSession(discussion);
    EXPECT_FALSE(fs::exists(directory / discussion));
    EXPECT_FALSE(fs::exists(directory / navigation));
    EXPECT_TRUE(registry.navigators().discussionFor(navigation).empty());
    EXPECT_TRUE(registry.navigators().navigationFor(discussion).empty());
    EXPECT_TRUE(registry.navigators().state(ROOT, registry.flows()).at("navigators").at(0).at("voyages").empty());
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
