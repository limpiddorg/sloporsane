#include <daemon/crewmates/crewmate_store.hpp>
#include <daemon/flows/flow_store.hpp>
#include <daemon/session/session_registry.hpp>
#include <gtest/gtest.h>
#include <cstdlib>

namespace {
using nlohmann::json;
namespace fs = std::filesystem;
const std::string ROOT = "/project", OTHER = "/other";

json save(const std::string& name = "Captain") {
    return {{"type", "crewmate.save"}, {"name", name}, {"prompt", "Review the changes"},
        {"flowIds", json::array()}, {"cocrewmateIds", json::array()}};
}

json flow() {
    json node = {{"id", "audit"}, {"name", "Audit"}, {"icon", "book"}, {"color", "blue"}, {"instructions", "Audit"},
        {"mode", "slop"}, {"criterion", "All checks pass"}, {"onSuccess", "Explain findings"}, {"onFailure", "Report blockers"},
        {"notify", true}, {"notifySuccess", true}, {"notifyFailure", true}, {"policy", "all"}, {"minimum", 1}, {"rules", json::array()}};
    return {{"id", ""}, {"name", "Audit"}, {"stages", json::array({json::array({node})})}};
}

class CrewmateStoreTest : public testing::Test {
protected:
    fs::path directory;
    void SetUp() override {
        auto pattern = (fs::current_path() / "crewmates-XXXXXX").string();
        ASSERT_NE(mkdtemp(pattern.data()), nullptr);
        directory = pattern;
    }
    void TearDown() override { std::error_code ignored; fs::remove_all(directory, ignored); }
};

void restoreVersionSixSchema(SessionDatabase& db) {
    db.execute(R"(
        DROP TABLE dive_follow_ups;
        ALTER TABLE messages RENAME TO shared_messages;
        CREATE TABLE messages(sender TEXT NOT NULL REFERENCES voyages ON DELETE CASCADE,
            receiver TEXT NOT NULL REFERENCES voyages ON DELETE CASCADE, text TEXT NOT NULL);
        INSERT INTO messages SELECT sender,receiver,text FROM shared_messages ORDER BY rowid;
        DROP TABLE shared_messages;
        CREATE INDEX sent ON messages(sender);
        CREATE INDEX received ON messages(receiver);
        PRAGMA user_version=6;
    )");
}

TEST_F(CrewmateStoreTest, ReusesVersionSixInPlaceAndKeepsHistoricalLinksWhenResumingAndStartingDives) {
    const auto legacy = directory / "navigators.sqlite";
    const auto current = directory / "crewmates.sqlite";
    EXPECT_FALSE(CrewmateStore::exists(directory));
    // Populate v6 directly, independently of the public API's current vocabulary.
    CrewmateStore{directory};
    ASSERT_TRUE(CrewmateStore::exists(directory));
    fs::rename(current, legacy);
    {
        SessionDatabase db(legacy);
        restoreVersionSixSchema(db);
        db.execute(R"(
            INSERT INTO navigators(id,workspace) VALUES('owner','/project'),('peer','/project');
            INSERT INTO revisions(navigator,revision,at,summary,name,prompt,peers) VALUES
                ('owner',1,10,'Created navigator','Navigator','Review voyageId','["peer"]'),
                ('owner',2,20,'Added listener: Voyage',NULL,NULL,NULL),
                ('peer',1,30,'Created navigator','Peer','Review','[]');
            INSERT INTO definitions VALUES('old','{"name":"Navigator flow"}');
            INSERT INTO links(navigator,added,removed,position,flow,digest,owned) VALUES('owner',1,2,0,'flow','old',1);
            INSERT INTO voyages(rowid,session,navigator,title,source,updated,navigation,kind,status,pause_reason) VALUES
                (3,'s','owner','Session','You',80,NULL,'session','idle',NULL),
                (7,'p','peer','Peer','You',60,NULL,'voyage','completed',NULL),
                (42,'v','owner','My voyage','Session',90,'worker','voyage','paused','validation');
            INSERT INTO turns VALUES('owner','v',0,'turn',1),('owner','v',1,'turn',2);
            INSERT INTO memories VALUES('global','owner',NULL,'Navigator note'),('local','owner','v','Voyage note');
            INSERT INTO listeners VALUES('watch','owner',2,NULL,'voyage','Voyage','Observe voyage','p','v',0,NULL,'You');
            INSERT INTO messages VALUES('v','p','Share voyage');
            INSERT INTO subscriptions VALUES('v','s');
            INSERT INTO logbook(seq,id,navigator,at,source,action,text,voyage,trigger_id) VALUES
                (1,'trigger','owner',40,'Voyage','Received trigger','Voyage memory','v','watch'),
                (2,'local-note','owner',50,'You','Added memory','Voyage memory','v',NULL),
                (3,'global-note','owner',60,'You','Updated memory','Navigator memory',NULL,NULL);
            INSERT INTO logbook(seq,id,navigator,at,source,action,text,session,voyage,parent) VALUES
                (5,'start','owner',70,'Session','Created voyage','Create a voyage','s','v',NULL),
                (7,'update','owner',80,'Session','Updated voyage','Updated voyage','s','v','start'),
                (8,'pause','owner',90,'Voyage','Awaiting validation','',NULL,'v','update');
        )");
    }
    ASSERT_TRUE(CrewmateStore::exists(directory));
    FlowStore flows(directory);
    json after;
    {
        CrewmateStore store(directory);
        EXPECT_EQ(store.kind("v"), "dive");
        EXPECT_EQ(store.owner(ROOT, "v"), "owner");
        EXPECT_EQ(store.discussionFor("worker"), "v");
        EXPECT_TRUE(store.diveCompleted("p"));
        EXPECT_FALSE(store.followUpAllowed("p"));
        const auto owner = store.state(ROOT, flows).at("crewmates")[0];
        EXPECT_EQ(owner.at("name"), "Navigator");
        EXPECT_EQ(owner.at("prompt"), "Review voyageId");
        EXPECT_EQ(owner.at("revision"), 2);
        EXPECT_EQ(owner.at("cocrewmateIds"), json::array({"peer"}));
        EXPECT_EQ(owner.at("disabledMcps"), json::array());
        EXPECT_EQ(owner.at("memories")[0].at("text"), "Navigator note");
        EXPECT_EQ(owner.at("revisions")[0].at("summary"), "Created crewmate");
        EXPECT_EQ(owner.at("revisions")[1].at("summary"), "Added listener: Voyage");
        const auto& snapshot = owner.at("revisions")[0].at("flows")[0];
        EXPECT_EQ(snapshot.at("crewmateId"), "owner");
        EXPECT_EQ(snapshot.at("definition").at("name"), "Navigator flow");
        const auto& listener = owner.at("listeners")[0];
        EXPECT_EQ(listener.at("kind"), "dive");
        EXPECT_EQ(listener.at("name"), "Voyage");
        EXPECT_EQ(listener.at("sourceSessionId"), "p");
        EXPECT_EQ(listener.at("targetSessionId"), "v");
        const auto& dive = owner.at("dives")[0];
        EXPECT_EQ(dive.at("title"), "My voyage");
        EXPECT_EQ(dive.at("objective"), "Create a voyage");
        EXPECT_EQ(dive.at("launchedAt"), 70);
        EXPECT_EQ(dive.at("sessionIds"), json::array({"s"}));
        EXPECT_EQ(dive.at("pauseReason"), "validation");
        EXPECT_EQ(dive.at("validationId"), "pause");
        EXPECT_EQ(dive.at("turns")[0].at("revision"), 1);
        EXPECT_EQ(dive.at("navigationTurns")[0].at("revision"), 2);
        EXPECT_EQ(dive.at("memories")[0].at("text"), "Voyage note");
        EXPECT_EQ(dive.at("exchanges")[0].at("messages")[0].at("text"), "Share voyage");
        const auto& events = owner.at("logbook");
        ASSERT_EQ(events.size(), 6u);
        EXPECT_EQ(events[0].at("source"), "Dive");
        EXPECT_EQ(events[0].at("action"), "Paused");
        EXPECT_EQ(events[1].at("action"), "Updated dive");
        EXPECT_EQ(events[1].at("text"), "Updated voyage");
        EXPECT_EQ(events[1].at("parentId"), "start");
        EXPECT_EQ(events[2].at("action"), "Created dive");
        EXPECT_EQ(events[2].at("diveId"), "v");
        EXPECT_EQ(events[3].at("text"), "Crewmate memory");
        EXPECT_EQ(events[4].at("text"), "Dive memory");
        EXPECT_EQ(events[5].at("triggerId"), "watch");
        EXPECT_EQ(events[5].at("source"), "Voyage");
        EXPECT_EQ(events[5].at("text"), "Voyage memory");
        EXPECT_EQ(store.lastEvent("v"), "pause");

        store.record(ROOT, "v", "resume", 2, dive.at("validationId").get<std::string>());
        store.log(ROOT, "owner", {{"source", "Dive"}, {"action", "Completed"}, {"diveId", "v"}, {"text", ""}});
        store.bind(ROOT, "owner", "new", "New dive", "Session");
        store.log(ROOT, "owner", {{"source", "Session"}, {"action", "Created dive"}, {"diveId", "new"},
            {"sessionId", "s"}, {"text", "New objective"}});
        after = store.state(ROOT, flows);
        const auto& dives = after.at("crewmates")[0].at("dives");
        ASSERT_EQ(dives.size(), 2u);
        EXPECT_EQ(dives[0].at("objective"), "New objective");
        EXPECT_EQ(dives[1].at("turns")[1].at("anchor"), "resume");
        EXPECT_EQ(dives[1].at("status"), "completed");
    }
    EXPECT_EQ(CrewmateStore(directory).state(ROOT, flows), after);
    EXPECT_FALSE(fs::exists(current));
    SessionDatabase db(legacy, true);
    SessionDatabase::Statement version(db, "PRAGMA user_version");
    ASSERT_TRUE(version.step());
    EXPECT_EQ(version.integer(0), 7);
    SessionDatabase::Statement persisted(db, "SELECT rowid, (SELECT action FROM logbook WHERE seq=5) FROM voyages WHERE session='v'");
    ASSERT_TRUE(persisted.step());
    EXPECT_EQ(persisted.integer(0), 42);
    EXPECT_EQ(persisted.text(1), "Created voyage");
}

TEST_F(CrewmateStoreTest, McpRestrictionsArePerCrewmateAndNeverRestoredFromProfileRevisions) {
    FlowStore flows(directory);
    json toggle{{"type", "crewmate.mcps"}, {"server", "slack"}, {"enabled", false}};
    {
        CrewmateStore store(directory);
        const auto id = store.apply(ROOT, save(), flows);
        store.apply(ROOT, save("Peer"), flows);
        toggle["crewmateId"] = id;
        EXPECT_EQ(store.apply(ROOT, toggle, flows), id);
        store.apply(ROOT, toggle, flows);
        toggle["server"] = "docs";
        store.apply(ROOT, toggle, flows);
        auto edit = save("Renamed");
        edit.update({{"crewmateId", id}, {"revision", 1}, {"disabledMcps", json::array()}});
        store.apply(ROOT, edit, flows);
    }
    CrewmateStore store(directory);
    auto crew = store.state(ROOT, flows).at("crewmates");
    ASSERT_EQ(crew.size(), 2u);
    EXPECT_EQ(crew[0].at("disabledMcps"), json::array({"docs", "slack"}));
    EXPECT_EQ(crew[1].at("disabledMcps"), json::array());
    EXPECT_EQ(crew[0].at("revision"), 2);
    for (const auto& revision : crew[0].at("revisions")) EXPECT_FALSE(revision.contains("disabledMcps"));
    toggle["enabled"] = true;
    EXPECT_THROW(store.apply(OTHER, toggle, flows), std::invalid_argument);
    store.apply(ROOT, toggle, flows);
    store.apply(ROOT, toggle, flows);
    crew = store.state(ROOT, flows).at("crewmates");
    EXPECT_EQ(crew[0].at("disabledMcps"), json::array({"slack"}));
    EXPECT_EQ(crew[0].at("revision"), 2);
}

TEST_F(CrewmateStoreTest, McpRestrictionRequiresAValidServerNameAndAnExplicitBoolean) {
    CrewmateStore store(directory);
    FlowStore flows(directory);
    const auto id = store.apply(ROOT, save(), flows);
    json toggle{{"type", "crewmate.mcps"}, {"crewmateId", id}, {"server", "docs"}};
    EXPECT_THROW(store.apply(ROOT, toggle, flows), std::invalid_argument);
    toggle["enabled"] = "false";
    EXPECT_THROW(store.apply(ROOT, toggle, flows), std::invalid_argument);
    toggle["enabled"] = false;
    for (const auto& value : json::array({"", "invalid/server", std::string(65, 'x'), 5})) {
        toggle["server"] = value;
        EXPECT_THROW(store.apply(ROOT, toggle, flows), std::invalid_argument);
    }
    const auto crew = store.state(ROOT, flows).at("crewmates");
    EXPECT_EQ(crew[0].at("disabledMcps"), json::array());
}

TEST_F(CrewmateStoreTest, ProjectsOnlyProvenShareOriginsAndGeneratedStopLabels) {
    CrewmateStore store(directory);
    FlowStore flows(directory);
    const auto id = store.apply(ROOT, save(), flows);
    const std::string source = "Co-navigator: Navigator: Voyage";
    const std::string projected = "Co-Crewmate: Navigator: Voyage";
    store.apply(ROOT, {{"type", "crewmate.listen"}, {"crewmateId", id}, {"revision", 1},
        {"listener", {{"kind", "webhook"}, {"name", source}, {"text", "Trigger"}}}}, flows);
    const auto trigger = store.state(ROOT, flows).at("crewmates")[0].at("listeners")[0].at("id");
    for (const auto* router : {"shared", "hook"}) store.bind(ROOT, id, router, source, source, "routing");
    for (const auto* dive : {"from-share", "from-hook", "unproven"}) store.bind(ROOT, id, dive, source, source);
    store.log(ROOT, id, {{"source", source}, {"action", "Received message"},
        {"routingId", "hook"}, {"triggerId", trigger}, {"text", source}});
    const auto receipt = store.log(ROOT, id, {{"source", source}, {"action", "Received message"},
        {"routingId", "shared"}, {"text", "Voyage was not running"}});
    const auto hook = store.log(ROOT, id, {{"source", source}, {"action", "Received trigger"},
        {"routingId", "hook"}, {"triggerId", trigger}, {"text", source}});
    auto launch = [&](const char* dive, const char* router, const std::string& parent) {
        store.log(ROOT, id, {{"source", source}, {"action", "Created voyage"}, {"diveId", dive},
            {"routingId", router}, {"parentId", parent}, {"text", source}});
    };
    launch("from-share", "shared", receipt);
    launch("from-hook", "hook", hook);
    launch("unproven", "hook", receipt); // A receipt on a different route is not proof.
    store.log(ROOT, id, {{"source", source}, {"action", "Updated voyage"}, {"diveId", "from-hook"},
        {"routingId", "shared"}, {"parentId", receipt}, {"text", source}});
    store.log(ROOT, id, {{"source", "Session"}, {"action", "Requested stop"}, {"diveId", "from-share"},
        {"text", "Voyage was not running"}});

    const auto profile = store.state(ROOT, flows).at("crewmates")[0];
    const auto& events = profile.at("logbook");
    ASSERT_EQ(events.size(), 8u);
    EXPECT_EQ(events[0].at("text"), "Dive was not running");
    EXPECT_EQ(events[1].at("source"), projected);
    EXPECT_EQ(events[2].at("source"), source);
    EXPECT_EQ(events[3].at("source"), source);
    EXPECT_EQ(events[4].at("source"), projected);
    EXPECT_EQ(events[5].at("source"), source);
    EXPECT_EQ(events[6].at("source"), projected);
    EXPECT_EQ(events[6].at("text"), "Voyage was not running");
    EXPECT_EQ(events[7].at("source"), source);
    EXPECT_EQ(events[7].at("triggerId"), trigger);
    const auto& dives = profile.at("dives");
    ASSERT_EQ(dives.size(), 3u);
    EXPECT_EQ(dives[0].at("source"), source);
    EXPECT_EQ(dives[1].at("source"), source);
    EXPECT_EQ(dives[2].at("source"), projected);
    EXPECT_EQ(dives[2].at("title"), source);
    EXPECT_EQ(dives[2].at("objective"), source);
}

TEST_F(CrewmateStoreTest, RejectsAmbiguousStorageInsteadOfHidingOneCatalog) {
    CrewmateStore{directory};
    fs::copy_file(directory / "crewmates.sqlite", directory / "navigators.sqlite");
    EXPECT_THROW(CrewmateStore::exists(directory), std::runtime_error);
    EXPECT_THROW(CrewmateStore{directory}, std::runtime_error);
}

TEST_F(CrewmateStoreTest, SnapshotsDefinitionsByContentAndPreservesTurnHistoryAfterDeletion) {
    FlowStore flows(directory);
    auto definition = flow();
    const auto flowId = flows.save(ROOT, definition);
    definition["id"] = flowId;
    auto create = save();
    create["flowIds"] = {flowId};
    std::string id;
    {
        CrewmateStore store(directory);
        id = store.apply(ROOT, create, flows);
        store.bind(ROOT, id, "dive", "First dive", "You");
        store.record(ROOT, "dive", "turn-a", 1);
        auto update = create;
        update.update({{"crewmateId", id}, {"revision", 1}, {"prompt", "Only review tests"}});
        EXPECT_EQ(store.apply(ROOT, update, flows), id);
        EXPECT_THROW(store.apply(ROOT, update, flows), std::invalid_argument);
        update["revision"] = 2;
        store.apply(ROOT, update, flows); // Identical save is not a revision.
        EXPECT_EQ(store.state(ROOT, flows).at("crewmates").at(0).at("revision"), 2);
        store.record(ROOT, "dive", "retracted", 2);
        store.retract("dive", "retracted");
        store.retract("another-dive", "turn-a");

        // A notification edit changes the etag but not FlowStore's execution version.
        definition["stages"][0][0]["notifySuccess"] = false;
        flows.save(ROOT, definition);
        const auto refreshed = store.state(ROOT, flows).at("crewmates").at(0);
        ASSERT_EQ(refreshed.at("revision"), 3);
        EXPECT_EQ(refreshed.at("revisions").back().at("flows").at(0).at("definition"), flows.definition(ROOT, flowId).at("flow"));
        store.record(ROOT, "dive", "turn-b", 3);
        flows.deleteFlow(ROOT, flowId);
    }
    CrewmateStore restored(directory);
    const auto state = restored.state(ROOT, flows);
    EXPECT_TRUE(state.at("flows").empty());
    const auto& crewmate = state.at("crewmates").at(0);
    EXPECT_EQ(crewmate.at("id"), id);
    EXPECT_TRUE(crewmate.at("flowIds").empty());
    const auto& revisions = crewmate.at("revisions");
    ASSERT_EQ(revisions.size(), 4u);
    EXPECT_EQ(revisions.at(0).at("prompt"), "Review the changes");
    EXPECT_EQ(revisions.at(3).at("prompt"), "Only review tests");
    EXPECT_EQ(revisions.at(3).at("name"), "Captain");
    EXPECT_EQ(revisions.at(0).at("flows"), revisions.at(1).at("flows"));
    EXPECT_TRUE(revisions.at(0).at("flows").at(0).at("definition").at("stages").at(0).at(0).at("notifySuccess").get<bool>());
    EXPECT_TRUE(revisions.at(3).at("flows").empty());
    EXPECT_EQ(crewmate.at("dives").at(0).at("turns"), json::parse(R"([{"anchor":"turn-a","revision":1},{"anchor":"turn-b","revision":3}])"));
    EXPECT_EQ(restored.state(ROOT, flows), state);
    const auto path = directory / "crewmates.sqlite";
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

TEST_F(CrewmateStoreTest, StoresOnlyChangedFieldsAndFlowPositions) {
    FlowStore flows(directory);
    CrewmateStore store(directory);
    const auto peer = store.apply(ROOT, save("Peer"), flows);
    const auto first = flows.save(ROOT, flow());
    auto other = flow();
    other["name"] = "Second";
    const auto second = flows.save(ROOT, other);
    auto request = save();
    request["flowIds"] = {first, second};
    request["cocrewmateIds"] = {peer};
    const auto id = store.apply(ROOT, request, flows);
    request.update({{"crewmateId", id}, {"revision", 1}, {"name", "Renamed"}});
    store.apply(ROOT, request, flows);
    request["revision"] = 2;
    request["cocrewmateIds"] = json::array();
    store.apply(ROOT, request, flows);
    other.update({{"id", second}, {"name", "Changed"}});
    flows.save(ROOT, other);
    const auto crewmate = store.state(ROOT, flows).at("crewmates").at(1);
    ASSERT_EQ(crewmate.at("revision"), 4);
    EXPECT_EQ(crewmate.at("name"), "Renamed");
    EXPECT_TRUE(crewmate.at("cocrewmateIds").empty());
    const auto& revisions = crewmate.at("revisions");
    EXPECT_EQ(revisions.at(0).at("name"), "Captain");
    EXPECT_EQ(revisions.at(1).at("cocrewmateIds").at(0), peer);
    EXPECT_TRUE(revisions.at(2).at("cocrewmateIds").empty());
    EXPECT_EQ(revisions.at(2).at("flows").at(1).at("name"), "Second");
    EXPECT_EQ(revisions.at(3).at("flows").at(1).at("name"), "Changed");
    SessionDatabase db(directory / "crewmates.sqlite", true);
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

TEST_F(CrewmateStoreTest, LegacyOwnedHumanValidationsStayVisibleWithoutAllowingNewOnes) {
    CrewmateStore store(directory);
    std::string id;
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
    {
        FlowStore flows(directory);
        id = store.apply(ROOT, save(), flows);
        EXPECT_THROW(flows.save(ROOT, definition, {}, id), std::invalid_argument);
        const auto legacy = flows.save(ROOT, definition);
        SessionDatabase db(directory / "flows.sqlite");
        SessionDatabase::Statement owner(db, "UPDATE flows SET navigatorId=? WHERE id=?");
        owner.bind(1, id);
        owner.bind(2, legacy);
        owner.step();
    }
    FlowStore reopened(directory);
    const auto state = store.state(ROOT, reopened);
    const auto& owned = state.at("flows").at(0);
    EXPECT_EQ(owned.at("crewmateId"), id);
    EXPECT_EQ(owned.at("humanValidationCount"), 1);
    const auto& saved = state.at("crewmates")[0].at("revisions").back().at("flows").at(0).at("definition");
    EXPECT_TRUE(saved.at("stages")[0][1].at("humanValidation"));
    EXPECT_FALSE(saved.at("stages")[0][2].at("humanValidationEnabled"));
    definition["id"] = owned.at("id");
    nodes[1]["humanValidationEnabled"] = false;
    EXPECT_THROW(reopened.save(ROOT, definition), std::invalid_argument);
    EXPECT_EQ(store.state(ROOT, reopened), state);
}

TEST_F(CrewmateStoreTest, SnapshotsOwnedFlowsOnlyForTheirOwnerAndPreservesScopeAfterDeletion) {
    FlowStore flows(directory);
    const auto user = flows.save(ROOT, flow());
    auto create = save();
    create["flowIds"] = {user};
    auto definition = flow();
    definition.update({{"name", "Private audit"}, {"graph", true}, {"crewmateCheckSupport", true}});
    auto& nodes = definition["stages"][0];
    auto gate = nodes[0];
    gate.update({{"id", "gate"}, {"crewmateCheck", true}, {"policy", "any"},
        {"instructions", "Review findings"}, {"criterion", ""}, {"onSuccess", ""}, {"onFailure", ""},
        {"notify", false}, {"notifySuccess", false}, {"notifyFailure", false},
        {"rules", {{{"agentId", "audit"}, {"event", "success"}, {"count", 1}, {"match", ""}, {"required", false}}}}});
    nodes.push_back(gate);
    EXPECT_THROW(flows.save(ROOT, definition), std::invalid_argument);
    std::string id;
    json original;
    {
        CrewmateStore store(directory);
        id = store.apply(ROOT, create, flows);
        const auto peer = store.apply(ROOT, save("Peer"), flows);
        const auto owned = flows.save(ROOT, definition, {}, id);
        const auto state = store.state(ROOT, flows);
        const auto& catalog = state.at("flows");
        ASSERT_EQ(catalog.size(), 2u);
        EXPECT_FALSE(catalog[0].contains("crewmateId"));
        EXPECT_FALSE(catalog[0].contains("humanValidationCount"));
        EXPECT_EQ(catalog[1].at("crewmateId"), id);
        EXPECT_EQ(catalog[1].at("humanValidationCount"), 0);
        const auto& owner = state.at("crewmates")[0];
        EXPECT_EQ(owner.at("flowIds"), json::array({user}));
        EXPECT_EQ(owner.at("revision"), 2);
        EXPECT_EQ(owner.at("revisions")[0].at("flows").size(), 1u);
        original = owner.at("revisions").back().at("flows");
        ASSERT_EQ(original.size(), 2u);
        EXPECT_FALSE(original[0].contains("crewmateId"));
        EXPECT_EQ(original[1].at("crewmateId"), id);
        EXPECT_EQ(original[1].at("definition"), flows.definition(ROOT, owned).at("flow"));
        EXPECT_TRUE(state.at("crewmates")[1].at("revisions").back().at("flows").empty());

        auto edit = create;
        edit.update({{"crewmateId", id}, {"revision", 2}});
        store.apply(ROOT, edit, flows);
        edit["flowIds"] = {owned};
        EXPECT_THROW(store.apply(ROOT, edit, flows), std::invalid_argument);
        edit.update({{"crewmateId", peer}, {"revision", 1}});
        EXPECT_THROW(store.apply(ROOT, edit, flows), std::invalid_argument);
        EXPECT_THROW(store.linkFlow(ROOT, id, owned, flows), std::invalid_argument);
        EXPECT_THROW(store.linkFlow(ROOT, peer, owned, flows), std::invalid_argument);
        EXPECT_EQ(store.state(ROOT, flows), state);

        definition["id"] = owned;
        nodes[1]["instructions"] = "Review test evidence";
        flows.save(ROOT, definition);
        const auto changed = store.state(ROOT, flows);
        EXPECT_EQ(changed.at("flows")[1].at("humanValidationCount"), 0);
        EXPECT_EQ(changed.at("crewmates")[0].at("revision"), 3);
        flows.deleteFlow(ROOT, owned);
    }
    const auto owner = CrewmateStore(directory).state(ROOT, flows).at("crewmates")[0];
    EXPECT_EQ(owner.at("flowIds"), json::array({user}));
    const auto& revisions = owner.at("revisions");
    ASSERT_EQ(revisions.size(), 4u);
    EXPECT_EQ(revisions[1].at("flows"), original);
    EXPECT_EQ(revisions[2].at("flows")[1].at("crewmateId"), id);
    EXPECT_EQ(revisions[2].at("flows")[1].at("definition").at("stages")[0][1].at("instructions"), "Review test evidence");
    EXPECT_EQ(revisions[3].at("flows"), revisions[0].at("flows"));
}

TEST_F(CrewmateStoreTest, DeletionHidesPendingWorkAndPurgesAllOwnedRecordsAfterRestart) {
    std::string id, owned, user;
    auto create = save();
    json before;
    {
        CrewmateStore store(directory);
        FlowStore flows(directory, {}, [&](const std::string& owner) { return store.isDeleted(owner); });
        user = flows.save(ROOT, flow());
        create["flowIds"] = {user};
        id = store.apply(ROOT, create, flows);
        owned = flows.save(ROOT, flow(), {}, id);
        store.bind(ROOT, id, "s", "Global", "You", "session");
        store.bind(ROOT, id, "v", "Dive", "You");
        store.bindNavigation(ROOT, "v", "worker");
        store.bind(ROOT, id, "r", "Route", "Hook", "routing");
        store.record(ROOT, "worker", "turn", 1);
        store.record(ROOT, "v", "turn", 1);
        store.apply(ROOT, {{"type", "crewmate.note"}, {"crewmateId", id}, {"text", "Remember"}}, flows);
        store.apply(ROOT, {{"type", "crewmate.note"}, {"crewmateId", id}, {"sessionId", "v"}, {"text", "Private"}}, flows);
        store.log(ROOT, id, {{"source", "Session"}, {"action", "Created dive"}, {"text", "Check tests"},
            {"sessionId", "s"}, {"diveId", "v"}});
        store.log(ROOT, id, {{"source", "Dive"}, {"action", "Completed"}, {"diveId", "v"}, {"text", ""},
            {"parentId", store.lastEvent("v")}});
        store.record(ROOT, "v", "followup", 1, {}, true);
        ASSERT_TRUE(store.followUpAllowed("v"));
        store.log(ROOT, id, {{"source", "Routing"}, {"action", "Completed"}, {"routingId", "r"}, {"text", "No action"}});
        before = store.state(ROOT, flows);
        ASSERT_EQ(before.at("crewmates")[0].at("revision"), 2);
        EXPECT_FALSE(before.at("crewmates")[0].contains("deleted"));
    }
    SessionDatabase(directory / "crewmates.sqlite").execute(R"(
        ALTER TABLE voyages DROP COLUMN pause_reason;
        ALTER TABLE navigators DROP COLUMN deleted;
        PRAGMA user_version=4;
    )");
    json remove{{"type", "crewmate.delete"}, {"crewmateId", id}, {"permanent", true}};
    {
        CrewmateStore store(directory);
        FlowStore flows(directory, {}, [&](const std::string& owner) { return store.isDeleted(owner); });
        EXPECT_FALSE(store.isDeleted(id));
        EXPECT_TRUE(store.isActive(id));
        EXPECT_THROW(store.apply(ROOT, remove, flows), std::invalid_argument);
        remove["revision"] = 1;
        EXPECT_THROW(store.apply(ROOT, remove, flows), std::invalid_argument);
        remove["revision"] = 2;
        EXPECT_THROW(store.apply(OTHER, remove, flows), std::invalid_argument);
        store.finishDeletion(id);
        EXPECT_TRUE(store.pendingDeletions().empty());
        EXPECT_EQ(store.state(ROOT, flows), before);
        EXPECT_EQ(store.apply(ROOT, remove, flows), id);
        EXPECT_TRUE(store.state(ROOT, flows).at("crewmates").empty());
    }
    CrewmateStore restored(directory);
    FlowStore flows(directory, {}, [&](const std::string& owner) { return restored.isDeleted(owner); });
    EXPECT_TRUE(restored.isDeleted(id));
    EXPECT_FALSE(restored.isActive(id));
    EXPECT_EQ(restored.pendingDeletions(), (std::vector<std::pair<std::string, std::string>>{{ROOT, id}}));
    EXPECT_EQ(restored.ownedSessions(id), (std::set<std::string>{"s", "v", "worker", "r"}));
    EXPECT_EQ(restored.owner(ROOT, "v"), id);
    EXPECT_EQ(restored.owner(ROOT, "s"), id);
    EXPECT_EQ(flows.crewmateId(ROOT, owned), id);
    const auto after = restored.state(ROOT, flows);
    ASSERT_EQ(after.at("flows").size(), 1u);
    EXPECT_EQ(after.at("flows").at(0).at("id"), user);
    EXPECT_TRUE(after.at("crewmates").empty());
    EXPECT_THROW(restored.logbook(ROOT, id), std::invalid_argument);
    EXPECT_THROW(restored.apply(ROOT, remove, flows), std::invalid_argument);
    create.update({{"crewmateId", id}, {"revision", 2}});
    EXPECT_THROW(restored.apply(ROOT, create, flows), std::invalid_argument);
    EXPECT_THROW(restored.apply(ROOT, {{"type", "crewmate.note"}, {"crewmateId", id}, {"text", "Edit"}}, flows), std::invalid_argument);
    EXPECT_THROW(restored.bind(ROOT, id, "new", "New", "You"), std::invalid_argument);
    EXPECT_THROW(restored.bindNavigation(ROOT, "v", "worker"), std::invalid_argument);
    EXPECT_THROW(restored.record(ROOT, "v", "new", 2), std::invalid_argument);
    EXPECT_THROW(restored.linkFlow(ROOT, id, user, flows), std::invalid_argument);

    flows.purgeCrewmate(id);
    SessionDatabase db(directory / "crewmates.sqlite");
    db.execute("CREATE TRIGGER fail BEFORE DELETE ON navigators BEGIN SELECT raise(ABORT, 'Interrupted'); END;");
    EXPECT_THROW(restored.finishDeletion(id), std::runtime_error);
    EXPECT_TRUE(restored.isDeleted(id));
    EXPECT_EQ(restored.ownedSessions(id).size(), 4u);
    EXPECT_FALSE(restored.lastEvent("v").empty());
    EXPECT_TRUE(restored.followUpAllowed("v"));
    db.execute("DROP TRIGGER fail");
    restored.finishDeletion(id);
    restored.finishDeletion(id);
    EXPECT_TRUE(restored.pendingDeletions().empty());
    EXPECT_FALSE(restored.isActive(id));
    EXPECT_FALSE(restored.isDeleted(id));
    EXPECT_TRUE(restored.ownedSessions(id).empty());
    EXPECT_FALSE(restored.followUpAllowed("v"));
    EXPECT_TRUE(restored.workspaceFor("worker").empty());
    EXPECT_EQ(CrewmateStore(directory).state(ROOT, flows), after);
    SessionDatabase::Statement remaining(db, "SELECT (SELECT count(*) FROM navigators)+(SELECT count(*) FROM voyages)+"
        "(SELECT count(*) FROM revisions)+(SELECT count(*) FROM links)+(SELECT count(*) FROM definitions)+"
        "(SELECT count(*) FROM memories)+(SELECT count(*) FROM turns)+(SELECT count(*) FROM subscriptions)+"
        "(SELECT count(*) FROM listeners)+(SELECT count(*) FROM logbook)+(SELECT count(*) FROM dive_follow_ups)");
    ASSERT_TRUE(remaining.step());
    EXPECT_EQ(remaining.integer(0), 0);
}

TEST_F(CrewmateStoreTest, DeletionDisablesTriggersAndUnlinksIncomingPeersWithoutLosingExchanges) {
    CrewmateStore store(directory);
    FlowStore flows(directory, {}, [&](const std::string& owner) { return store.isDeleted(owner); });
    const auto peer = store.apply(ROOT, save("Peer"), flows);
    auto create = save();
    create["cocrewmateIds"] = {peer};
    const auto id = store.apply(ROOT, create, flows);
    store.bind(ROOT, id, "v", "Dive", "You");
    store.bind(ROOT, peer, "p", "Other", "You");
    auto link = save("Peer");
    link.update({{"crewmateId", peer}, {"revision", 1}, {"cocrewmateIds", {id}}});
    store.apply(ROOT, link, flows);
    store.exchange(ROOT, "p", "v", "Question");
    store.exchange(ROOT, "v", "p", "Reply");
    store.log(ROOT, peer, {{"source", "You"}, {"action", "Shared"}, {"diveId", "p"}, {"text", "Question"}});
    store.apply(ROOT, {{"type", "crewmate.note"}, {"crewmateId", peer}, {"text", "Preserve"}}, flows);
    store.apply(ROOT, {{"type", "crewmate.listen"}, {"crewmateId", peer}, {"revision", 2},
        {"listener", {{"kind", "dive"}, {"sourceSessionId", "v"}, {"name", "After"}, {"text", "Review"}}}}, flows);
    store.apply(ROOT, {{"type", "crewmate.listen"}, {"crewmateId", peer}, {"revision", 3},
        {"listener", {{"kind", "webhook"}, {"name", "Other hook"}, {"text", "Other work"}}}}, flows);
    store.apply(ROOT, {{"type", "crewmate.listen"}, {"crewmateId", id}, {"revision", 1},
        {"listener", {{"kind", "interval"}, {"minutes", 1}, {"name", "Timer"}, {"text", "Review"}}}}, flows);
    store.apply(ROOT, {{"type", "crewmate.listen"}, {"crewmateId", id}, {"revision", 2},
        {"listener", {{"kind", "webhook"}, {"name", "Hook"}, {"text", "Review"}}}}, flows);
    const auto deadline = store.nextDeadline().value();
    const auto before = store.state(ROOT, flows).at("crewmates");
    store.log(ROOT, id, {{"source", "Hook"}, {"action", "Triggered"}, {"text", "Review"},
        {"triggerId", before[1].at("listeners")[1].at("id")}});
    store.apply(ROOT, {{"type", "crewmate.delete"}, {"crewmateId", id}, {"revision", 3}, {"permanent", true}}, flows);
    EXPECT_FALSE(store.nextDeadline());
    EXPECT_TRUE(store.due(deadline).empty());
    const auto after = store.state(ROOT, flows).at("crewmates");
    ASSERT_EQ(after.size(), 1u);
    EXPECT_FALSE(after[0].contains("deleted"));
    EXPECT_EQ(after[0].at("revision"), 5);
    EXPECT_EQ(after[0].at("listeners"), json::array({before[0].at("listeners").at(1)}));
    EXPECT_TRUE(after[0].at("cocrewmateIds").empty());
    EXPECT_EQ(after[0].at("revisions").at(3), before[0].at("revisions").back());
    EXPECT_EQ(after[0].at("logbook"), before[0].at("logbook"));
    EXPECT_EQ(after[0].at("memories"), before[0].at("memories"));
    auto preserved = before[0].at("dives");
    preserved[0].at("exchanges")[0]["peerName"] = "Captain";
    EXPECT_EQ(after[0].at("dives"), preserved);
    EXPECT_THROW(store.exchange(ROOT, "v", "p", "Message"), std::invalid_argument);
    EXPECT_THROW(store.exchange(ROOT, "p", "v", "Message"), std::invalid_argument);
    link["revision"] = 4;
    EXPECT_THROW(store.apply(ROOT, link, flows), std::invalid_argument);
    link["revision"] = 5;
    EXPECT_THROW(store.apply(ROOT, link, flows), std::invalid_argument);
    store.finishDeletion(id);
    EXPECT_EQ(CrewmateStore(directory).state(ROOT, flows).at("crewmates"), after);
    EXPECT_THROW(store.exchange(ROOT, "p", "v", "Message"), std::invalid_argument);
    store.apply(ROOT, {{"type", "crewmate.delete"}, {"crewmateId", peer}, {"revision", 5}, {"permanent", true}}, flows);
    store.finishDeletion(peer);
    SessionDatabase db(directory / "crewmates.sqlite", true);
    SessionDatabase::Statement remaining(db, "SELECT (SELECT count(*) FROM messages)+(SELECT count(*) FROM listeners)");
    ASSERT_TRUE(remaining.step());
    EXPECT_EQ(remaining.integer(0), 0);
}

TEST_F(CrewmateStoreTest, MigratesLogicalDeletionsAndPreservesSharedMessagesAndHistoricalFlowDefinitions) {
    FlowStore flows(directory);
    const auto user = flows.save(ROOT, flow());
    auto create = save();
    create["flowIds"] = {user};
    std::string id;
    json surviving;
    {
        CrewmateStore store(directory);
        const auto peer = store.apply(ROOT, create, flows);
        auto edit = save();
        edit.update({{"crewmateId", peer}, {"revision", 1}});
        store.apply(ROOT, edit, flows); // Only a historical revision references this definition on the survivor.
        create.update({{"name", "Reviewer"}, {"cocrewmateIds", {peer}}});
        id = store.apply(ROOT, create, flows);
        store.bind(ROOT, id, "legacy", "Old dive", "You");
        store.bind(ROOT, peer, "current", "Dive", "You");
        store.exchange(ROOT, "legacy", "current", "First");
        store.exchange(ROOT, "legacy", "current", "Second");
        surviving = store.state(ROOT, flows).at("crewmates")[0];
    }
    {
        SessionDatabase db(directory / "crewmates.sqlite");
        restoreVersionSixSchema(db);
        db.execute("UPDATE navigators SET deleted=1 WHERE id=(SELECT navigator FROM voyages WHERE session='legacy')");
    }
    CrewmateStore restored(directory);
    EXPECT_EQ(restored.pendingDeletions(), (std::vector<std::pair<std::string, std::string>>{{ROOT, id}}));
    EXPECT_EQ(restored.ownedSessions(id), std::set<std::string>{"legacy"});
    restored.finishDeletion(id);
    surviving["dives"][0]["exchanges"][0]["peerName"] = "Reviewer";
    EXPECT_EQ(CrewmateStore(directory).state(ROOT, flows).at("crewmates"), json::array({surviving}));
}

void restoreVersionThreeSchema(const fs::path& directory) {
    SessionDatabase(directory / "crewmates.sqlite").execute(R"(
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
    SessionDatabase(directory / "crewmates.sqlite").execute(R"(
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

TEST_F(CrewmateStoreTest, LinksUserFlowsOnceWithoutReplacingSettingsOrOlderLinks) {
    FlowStore flows(directory);
    const auto first = flows.save(ROOT, flow());
    const auto second = flows.save(ROOT, flow());
    const auto foreign = flows.save(OTHER, flow());
    std::string id, peer;
    auto create = save("Reviewer");
    {
        CrewmateStore store(directory);
        peer = store.apply(ROOT, save("Peer"), flows);
        create.update({{"flowIds", {second}}, {"cocrewmateIds", {peer}}, {"prompt", "Review tests"}});
        id = store.apply(ROOT, create, flows);
    }
    // Version 1 had no scope column. Its links remain user links.
    restoreVersionTwoSchema(directory);
    SessionDatabase(directory / "crewmates.sqlite").execute("ALTER TABLE links DROP COLUMN owned; PRAGMA user_version=1;");
    CrewmateStore store(directory);
    const auto owned = flows.save(ROOT, flow(), {}, id);
    store.linkFlow(ROOT, id, first, flows);
    store.linkFlow(ROOT, id, first, flows);
    EXPECT_THROW(store.linkFlow(OTHER, id, foreign, flows), std::invalid_argument);
    EXPECT_THROW(store.linkFlow(ROOT, id, foreign, flows), std::invalid_argument);
    create.update({{"crewmateId", id}, {"revision", 1}});
    EXPECT_THROW(store.apply(ROOT, create, flows), std::invalid_argument);
    const auto crewmate = store.state(ROOT, flows).at("crewmates")[1];
    EXPECT_EQ(crewmate.at("revision"), 2);
    EXPECT_EQ(crewmate.at("name"), "Reviewer");
    EXPECT_EQ(crewmate.at("prompt"), "Review tests");
    EXPECT_EQ(crewmate.at("cocrewmateIds"), json::array({peer}));
    EXPECT_EQ(crewmate.at("flowIds"), json::array({second, first}));
    const auto& links = crewmate.at("revisions").back().at("flows");
    ASSERT_EQ(links.size(), 3u);
    EXPECT_EQ(links[0].at("id"), second);
    EXPECT_EQ(links[1].at("id"), first);
    EXPECT_EQ(links[2].at("id"), owned);
    EXPECT_EQ(links[2].at("crewmateId"), id);
}

TEST_F(CrewmateStoreTest, RejectsInvalidAndCrossWorkspaceReferencesWithoutPartialWrites) {
    FlowStore flows(directory);
    CrewmateStore store(directory);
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
    request["cocrewmateIds"] = {foreign};
    EXPECT_THROW(store.apply(ROOT, request, flows), std::invalid_argument);
    request["cocrewmateIds"] = {id, id};
    EXPECT_THROW(store.apply(ROOT, request, flows), std::invalid_argument);
    request.update({{"crewmateId", id}, {"revision", 1}, {"cocrewmateIds", {id}}});
    EXPECT_THROW(store.apply(ROOT, request, flows), std::invalid_argument);
    request["cocrewmateIds"] = json::array();
    request["prompt"] = std::string(32769, 'x');
    EXPECT_THROW(store.apply(ROOT, request, flows), std::invalid_argument);
    request["prompt"] = "Test";
    request["revision"] = 1.5;
    EXPECT_THROW(store.apply(ROOT, request, flows), std::invalid_argument);
    request["revision"] = 1;
    EXPECT_THROW(store.apply(OTHER, request, flows), std::invalid_argument);
    EXPECT_EQ(store.state(ROOT, flows), before);
}

TEST_F(CrewmateStoreTest, BindsOneNavigationPerDiveAndKeepsTurnRevisionsSeparate) {
    FlowStore flows(directory);
    {
        CrewmateStore store(directory);
        const auto id = store.apply(ROOT, save(), flows);
        const auto foreign = store.apply(OTHER, save(), flows);
        store.bind(ROOT, id, "dive", "First", "You");
        store.bind(OTHER, foreign, "other", "Second", "You");
        EXPECT_TRUE(store.navigationFor("dive").empty());
        EXPECT_TRUE(store.discussionFor("dive").empty());
        EXPECT_FALSE(store.state(ROOT, flows).at("crewmates").at(0).at("dives").at(0).contains("navigationSessionId"));
        EXPECT_THROW(store.bindNavigation(ROOT, "unknown", "navigation"), std::invalid_argument);
        EXPECT_THROW(store.bindNavigation(ROOT, "other", "navigation"), std::invalid_argument);
        EXPECT_THROW(store.bindNavigation(ROOT, "dive", "other"), std::invalid_argument);
        EXPECT_THROW(store.bindNavigation(ROOT, "dive", "dive"), std::invalid_argument);
        EXPECT_THROW(store.bindNavigation(ROOT, "dive", ""), std::invalid_argument);
        store.bindNavigation(ROOT, "dive", "navigation");
        EXPECT_THROW(store.bindNavigation(ROOT, "dive", "new"), std::invalid_argument);
        EXPECT_THROW(store.bindNavigation(ROOT, "navigation", "new"), std::invalid_argument);
        EXPECT_THROW(store.bindNavigation(OTHER, "other", "navigation"), std::invalid_argument);
        EXPECT_THROW(store.bind(ROOT, id, "navigation", "Duplicate", "You"), std::invalid_argument);
        EXPECT_EQ(store.owner(ROOT, "dive"), id);
        EXPECT_TRUE(store.owner(ROOT, "navigation").empty());
        EXPECT_THROW(store.record(OTHER, "navigation", "turn", 1), std::invalid_argument);
        EXPECT_THROW(store.record(ROOT, "navigation", "turn", 2), std::invalid_argument);
        store.record(ROOT, "dive", "turn", 1);
        auto update = save("Updated");
        update.update({{"crewmateId", id}, {"revision", 1}});
        store.apply(ROOT, update, flows);
        store.record(ROOT, "navigation", "turn", 2);
        store.record(ROOT, "navigation", "retracted", 2);
        store.retract("navigation", "retracted");
    }
    CrewmateStore restored(directory);
    EXPECT_EQ(restored.navigationFor("dive"), "navigation");
    EXPECT_EQ(restored.discussionFor("navigation"), "dive");
    EXPECT_EQ(restored.workspaceFor("navigation"), ROOT);
    const auto dives = restored.state(ROOT, flows).at("crewmates").at(0).at("dives");
    ASSERT_EQ(dives.size(), 1u);
    EXPECT_EQ(dives.at(0).at("navigationSessionId"), "navigation");
    EXPECT_EQ(dives.at(0).at("turns"), json::parse(R"([{"anchor":"turn","revision":1}])"));
    EXPECT_EQ(dives.at(0).at("navigationTurns"), json::parse(R"([{"anchor":"turn","revision":2}])"));
    restored.retract("navigation", "turn");
    const auto after = restored.state(ROOT, flows).at("crewmates").at(0).at("dives").at(0);
    EXPECT_TRUE(after.at("navigationTurns").empty());
    EXPECT_EQ(after.at("turns"), dives.at(0).at("turns"));
}

TEST_F(CrewmateStoreTest, MigratesVersionOneDiscussionTurnsInRecordedOrder) {
    FlowStore flows(directory);
    const auto user = flows.save(ROOT, flow());
    {
        CrewmateStore store(directory);
        auto create = save();
        create["flowIds"] = {user};
        const auto id = store.apply(ROOT, create, flows);
        store.bind(ROOT, id, "dive", "First", "You");
        store.record(ROOT, "dive", "z", 1);
        store.record(ROOT, "dive", "a", 1);
    }
    restoreVersionTwoSchema(directory);
    SessionDatabase(directory / "crewmates.sqlite").execute(R"(
        ALTER TABLE links DROP COLUMN owned;
        PRAGMA user_version=1;
    )");
    CrewmateStore restored(directory);
    restored.bindNavigation(ROOT, "dive", "navigation");
    restored.record(ROOT, "navigation", "z", 1);
    const auto crewmate = restored.state(ROOT, flows).at("crewmates").at(0);
    EXPECT_EQ(crewmate.at("flowIds"), json::array({user}));
    EXPECT_EQ(crewmate.at("revision"), 1);
    const auto& dive = crewmate.at("dives").at(0);
    EXPECT_EQ(dive.at("turns"), json::parse(R"([{"anchor":"z","revision":1},{"anchor":"a","revision":1}])"));
    EXPECT_EQ(dive.at("navigationTurns"), json::parse(R"([{"anchor":"z","revision":1}])"));
}

TEST_F(CrewmateStoreTest, MigratesVersionTwoWithoutChangingFlowOwnershipOrTurnRevisions) {
    FlowStore flows(directory);
    json revisions;
    {
        CrewmateStore store(directory);
        const auto id = store.apply(ROOT, save(), flows);
        store.bind(ROOT, id, "dive", "First", "You");
        flows.save(ROOT, flow(), {}, id);
        revisions = store.state(ROOT, flows).at("crewmates").at(0).at("revisions");
        ASSERT_EQ(revisions.at(1).at("flows").at(0).at("crewmateId"), id);
        store.record(ROOT, "dive", "turn", 2);
    }
    restoreVersionTwoSchema(directory);
    CrewmateStore restored(directory);
    restored.bindNavigation(ROOT, "dive", "navigation");
    restored.record(ROOT, "navigation", "turn", 2);
    const auto crewmate = restored.state(ROOT, flows).at("crewmates").at(0);
    EXPECT_EQ(crewmate.at("revisions"), revisions);
    EXPECT_TRUE(crewmate.at("flowIds").empty());
    const auto& dive = crewmate.at("dives").at(0);
    EXPECT_EQ(dive.at("turns"), json::parse(R"([{"anchor":"turn","revision":2}])"));
    EXPECT_EQ(dive.at("navigationTurns"), dive.at("turns"));
}

TEST_F(CrewmateStoreTest, MigratesExistingDivesAndKeepsSeparateSessionAndRoutingJournals) {
    FlowStore flows(directory);
    std::string id;
    json original;
    {
        CrewmateStore store(directory);
        id = store.apply(ROOT, save(), flows);
        store.bind(ROOT, id, "v", "Dive", "You");
        store.bindNavigation(ROOT, "v", "worker");
        store.record(ROOT, "v", "d", 1);
        store.record(ROOT, "worker", "n", 1);
        store.apply(ROOT, {{"type", "crewmate.note"}, {"crewmateId", id}, {"text", "Global"}}, flows);
        store.apply(ROOT, {{"type", "crewmate.note"}, {"crewmateId", id}, {"text", "Local"}, {"sessionId", "v"}}, flows);
        store.apply(ROOT, {{"type", "crewmate.listen"}, {"crewmateId", id}, {"revision", 1},
            {"listener", {{"kind", "webhook"}, {"name", "Hook"}, {"text", "Review"}, {"targetSessionId", "v"}}}}, flows);
        original = store.state(ROOT, flows);
        // Version three retained turn history but had no lifecycle status.
        original.at("crewmates")[0].at("dives")[0].update({{"status", "paused"}, {"running", false}});
    }
    restoreVersionThreeSchema(directory);
    {
        CrewmateStore store(directory);
        EXPECT_EQ(store.state(ROOT, flows), original);
        EXPECT_EQ(store.kind("v"), "dive");
        EXPECT_TRUE(store.kind("missing").empty());
        EXPECT_THROW(store.bind(ROOT, id, "invalid", "Bad", "You", "invalid"), std::invalid_argument);
        store.bind(ROOT, id, "s", "Global", "You", "session");
        store.bind(ROOT, id, "r", "Route", "Hook", "routing");
        for (const auto* context : {"s", "r"}) {
            EXPECT_EQ(store.owner(ROOT, context), id);
            EXPECT_EQ(store.workspaceFor(context), ROOT);
            EXPECT_THROW(store.bindNavigation(ROOT, context, "new-worker"), std::invalid_argument);
            EXPECT_THROW(store.apply(ROOT, {{"type", "crewmate.note"}, {"crewmateId", id}, {"text", "Local"},
                {"sessionId", context}}, flows), std::invalid_argument);
            store.record(ROOT, context, "turn", 2);
        }
    }
    CrewmateStore restored(directory);
    EXPECT_EQ(restored.kind("s"), "session");
    EXPECT_EQ(restored.kind("r"), "routing");
    EXPECT_EQ(restored.diveSessionIds(), (std::unordered_set<std::string>{"v", "s", "r"}));
    const auto crewmate = restored.state(ROOT, flows).at("crewmates").at(0);
    EXPECT_EQ(crewmate.at("dives"), original.at("crewmates")[0].at("dives"));
    EXPECT_EQ(crewmate.at("dives")[0].at("status"), "paused");
    EXPECT_TRUE(crewmate.at("dives")[0].at("sessionIds").empty());
    EXPECT_FALSE(crewmate.at("dives")[0].contains("objective"));
    EXPECT_FALSE(crewmate.at("dives")[0].contains("launchedAt"));
    EXPECT_EQ(crewmate.at("sessions").at(0).at("sessionId"), "s");
    EXPECT_EQ(crewmate.at("routing").at(0).at("sessionId"), "r");
    for (const auto* key : {"sessions", "routing"}) {
        ASSERT_EQ(crewmate.at(key).size(), 1u);
        EXPECT_TRUE(crewmate.at(key)[0].at("memories").empty());
        EXPECT_EQ(crewmate.at(key)[0].at("turns"), json::parse(R"([{"anchor":"turn","revision":2}])"));
    }
}

TEST_F(CrewmateStoreTest, KeepsDivesInReverseLaunchOrderAcrossUpdatesAndRestarts) {
    FlowStore flows(directory);
    {
        CrewmateStore store(directory);
        const auto id = store.apply(ROOT, save(), flows);
        store.bind(ROOT, id, "legacy", "Legacy", "You");
        store.bind(ROOT, id, "direct", "First", "You");
        store.log(ROOT, id, {{"source", "You"}, {"action", "Received message"}, {"diveId", "direct"}, {"text", "Start"}});
        store.bind(ROOT, id, "assigned", "Second", "Session");
        store.log(ROOT, id, {{"source", "Session"}, {"action", "Created dive"}, {"diveId", "assigned"}, {"text", "Check"}});
        // Force a tie at launch, then make the older dives the most recently active.
        SessionDatabase(directory / "crewmates.sqlite").execute("UPDATE logbook SET at=100; UPDATE voyages SET updated=100");
        store.log(ROOT, id, {{"source", "You"}, {"action", "Received message"}, {"diveId", "direct"}, {"text", "Continue"}});
        store.log(ROOT, id, {{"source", "Dive"}, {"action", "Completed"}, {"diveId", "legacy"}, {"text", ""}});
    }
    const auto dives = CrewmateStore(directory).state(ROOT, flows).at("crewmates")[0].at("dives");
    ASSERT_EQ(dives.size(), 3u);
    EXPECT_EQ(dives[0].at("sessionId"), "assigned");
    EXPECT_EQ(dives[0].at("launchedAt"), 100);
    EXPECT_EQ(dives[1].at("sessionId"), "direct");
    EXPECT_EQ(dives[1].at("launchedAt"), 100);
    EXPECT_EQ(dives[1].at("objective"), "Start");
    EXPECT_GT(dives[1].at("updatedAt"), dives[0].at("updatedAt"));
    EXPECT_EQ(dives[2].at("sessionId"), "legacy");
    EXPECT_FALSE(dives[2].contains("launchedAt"));
}

TEST_F(CrewmateStoreTest, PersistsCausalLogbookAndFindsLinkedSessionsBeyondTheLatestPage) {
    FlowStore flows(directory);
    std::string id, first, linked, latest;
    json event{{"source", "You"}, {"action", "Received message"}, {"text", "Review"}, {"sessionId", "s"}, {"diveId", ""}};
    {
        CrewmateStore store(directory);
        id = store.apply(ROOT, save(), flows);
        store.bind(ROOT, id, "v", "Dive", "You");
        store.bind(ROOT, id, "s", "Global", "You", "session");
        store.bind(ROOT, id, "other", "Other", "You", "session");
        store.bind(ROOT, id, "r", "Route", "Hook", "routing");
        store.apply(ROOT, {{"type", "crewmate.listen"}, {"crewmateId", id}, {"revision", 1},
            {"listener", {{"kind", "webhook"}, {"name", "Hook"}, {"text", "Review"}}}}, flows);
        const auto trigger = store.state(ROOT, flows).at("crewmates")[0].at("listeners")[0].at("id");
        first = store.log(ROOT, id, event);
        event.update({{"action", "Created dive"}, {"parentId", first}, {"triggerId", trigger}, {"routingId", "r"}, {"diveId", "v"}});
        linked = store.log(ROOT, id, event);
        store.log(ROOT, id, event);
        auto other = event;
        other["sessionId"] = "other";
        other["action"] = "Waiting for input";
        store.log(ROOT, id, other);
        for (int i = 0; i < 100; ++i)
            latest = store.log(ROOT, id, {{"source", "Crewmate"}, {"action", "update"}, {"text", std::to_string(i)}, {"diveId", "v"}});
    }
    CrewmateStore restored(directory);
    const auto crewmate = restored.state(ROOT, flows).at("crewmates")[0];
    const auto& dive = crewmate.at("dives").at(0);
    EXPECT_EQ(dive.at("sessionIds"), json::array({"other", "s"}));
    EXPECT_EQ(dive.at("objective"), "Review");
    EXPECT_EQ(dive.at("status"), "paused");
    const auto& page = crewmate.at("logbook");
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
    EXPECT_FALSE(oldest.back().contains("diveId"));
    EXPECT_FALSE(oldest.back().contains("parentId"));
    EXPECT_GT(oldest[2].at("at").get<std::int64_t>(), 0);
    EXPECT_EQ(dive.at("launchedAt"), oldest[2].at("at"));
    event.update({{"id", linked}, {"at", oldest[2].at("at")}});
    EXPECT_EQ(oldest[2], event);
    EXPECT_TRUE(restored.logbook(ROOT, id, first).empty());
    restored.eraseDive("s");
    EXPECT_EQ(restored.state(ROOT, flows).at("crewmates")[0].at("dives")[0].at("sessionIds"), json::array({"other"}));
    restored.eraseDive("v");
    EXPECT_TRUE(restored.state(ROOT, flows).at("crewmates")[0].at("dives").empty());
    EXPECT_EQ(restored.logbook(ROOT, id, next.back().at("id")), oldest);
}

TEST_F(CrewmateStoreTest, NormalizesDiveOutcomesWithoutRefreshingLinkedSessionActivity) {
    FlowStore flows(directory);
    CrewmateStore store(directory);
    const auto id = store.apply(ROOT, save(), flows);
    store.bind(ROOT, id, "s", "Global", "You", "session");
    store.bind(ROOT, id, "v", "Dive", "You");
    const std::string prefix(8188, 'a');
    const auto longText = prefix + "€ continued";
    store.log(ROOT, id, {{"source", "Session"}, {"action", "Created dive"}, {"sessionId", "s"},
        {"diveId", "v"}, {"text", longText}});
    const std::vector<std::pair<std::string, std::string>> outcomes{{"Waiting for input", ""}, {"Waiting for you", ""},
        {"Cancelled", "interrupted"}, {"Failed", "interrupted"}, {"Stopped", "interrupted"},
        {"Awaiting validation", "validation"}, {"Paused", ""}, {"cOmPlEtEd", ""}};
    for (const auto& [action, expected] : outcomes) {
        // Make a missed activity update observable even when two writes occur in the same millisecond.
        SessionDatabase(directory / "crewmates.sqlite").execute("UPDATE voyages SET updated=0");
        store.log(ROOT, id, {{"source", "Dive"}, {"action", action}, {"diveId", "v"}, {"text", ""}});
        const auto crewmate = store.state(ROOT, flows).at("crewmates")[0];
        const auto& dive = crewmate.at("dives").at(0);
        const auto& result = crewmate.at("logbook").at(0);
        EXPECT_EQ(dive.at("status"), action == "cOmPlEtEd" ? "completed" : "paused");
        if (expected.empty()) EXPECT_FALSE(dive.contains("pauseReason"));
        else EXPECT_EQ(dive.at("pauseReason"), expected);
        EXPECT_EQ(dive.at("objective"), prefix + "...");
        EXPECT_EQ(result.at("action"), action == "cOmPlEtEd" ? action : "Paused");
        EXPECT_EQ(result.at("text"), "");
        EXPECT_EQ(result.at("diveId"), "v");
        EXPECT_GT(result.at("at").get<std::int64_t>(), 0);
        EXPECT_EQ(dive.at("updatedAt"), result.at("at"));
        EXPECT_EQ(crewmate.at("sessions")[0].at("updatedAt"), 0);
        if (expected == "validation") store.record(ROOT, "v", "decision", 1, result.at("id").get<std::string>());
    }
}

TEST_F(CrewmateStoreTest, RestartsOnlyActiveDivesAsInterruptedAndKeepsCompletedDivesClosed) {
    FlowStore flows(directory);
    std::string id;
    json logbook;
    {
        CrewmateStore store(directory);
        id = store.apply(ROOT, save(), flows);
        for (const auto* key : {"active", "validation", "done"}) {
            store.bind(ROOT, id, key, key, "You");
            store.record(ROOT, key, "first", 1);
        }
        store.log(ROOT, id, {{"source", "Dive"}, {"action", "Awaiting validation"}, {"diveId", "validation"}, {"text", ""}});
        store.log(ROOT, id, {{"source", "Dive"}, {"action", "Completed"}, {"diveId", "done"}, {"text", ""}});
        logbook = store.logbook(ROOT, id);
    }
    CrewmateStore restored(directory);
    EXPECT_EQ(restored.logbook(ROOT, id), logbook);
    EXPECT_TRUE(restored.diveCompleted("done"));
    EXPECT_FALSE(restored.diveCompleted("validation"));
    EXPECT_THROW(restored.record(ROOT, "done", "second", 1), std::logic_error);
    restored.setDiveRunning("done", true);
    restored.log(ROOT, id, {{"source", "Dive"}, {"action", "Failed"}, {"diveId", "done"}, {"text", ""}});
    const auto dives = restored.state(ROOT, flows).at("crewmates")[0].at("dives");
    ASSERT_EQ(dives.size(), 3u);
    for (const auto& dive : dives) {
        EXPECT_EQ(dive.at("turns"), json::parse(R"([{"anchor":"first","revision":1}])"));
        EXPECT_EQ(dive.at("running"), false);
        if (dive.at("sessionId") == "done") {
            EXPECT_EQ(dive.at("status"), "completed");
            EXPECT_FALSE(dive.contains("pauseReason"));
        } else {
            EXPECT_EQ(dive.at("status"), "paused");
            EXPECT_EQ(dive.at("pauseReason"), dive.at("sessionId") == "active" ? "interrupted" : "validation");
        }
    }
}

TEST_F(CrewmateStoreTest, OnlyDirectUnretractedHumanTurnsAfterCompletionEnableFollowUps) {
    FlowStore flows(directory);
    std::string id;
    const json completed{{"source", "Dive"}, {"action", "Completed"}, {"diveId", "v"}, {"text", ""}};
    {
        CrewmateStore store(directory);
        id = store.apply(ROOT, save(), flows);
        store.bind(ROOT, id, "v", "Dive", "You");
        store.bindNavigation(ROOT, "v", "worker");
        store.record(ROOT, "v", "initial", 1, {}, true);
        store.log(ROOT, id, {{"source", "You"}, {"action", "Received message"}, {"diveId", "v"}, {"text", "Review"}});
        store.log(ROOT, id, completed);
        store.log(ROOT, id, {{"source", "You"}, {"action", "Received message"}, {"diveId", "v"}, {"text", "Queued"}});
        EXPECT_FALSE(store.followUpAllowed("v"));
        EXPECT_FALSE(store.state(ROOT, flows).at("crewmates")[0].at("dives")[0].at("followUpAllowed").get<bool>());
        EXPECT_THROW(store.record(ROOT, "worker", "nav", 1, {}, true), std::logic_error);
        EXPECT_THROW(store.record(ROOT, "v", "initial", 1, {}, true), std::runtime_error);
        EXPECT_THROW(store.record(ROOT, "v", "mission", 1), std::logic_error);
        store.record(ROOT, "v", "withdrawn", 1, {}, true);
        EXPECT_TRUE(store.followUpAllowed("v"));
        store.retract("v", "withdrawn");
        EXPECT_FALSE(store.followUpAllowed("v"));
        EXPECT_THROW(store.record(ROOT, "v", "mission", 1), std::logic_error);
        store.record(ROOT, "v", "human", 1, {}, true);
        store.record(ROOT, "v", "later", 1, {}, true);
        store.retract("v", "later");
        EXPECT_TRUE(store.diveCompleted("v"));
    }
    CrewmateStore restored(directory);
    EXPECT_TRUE(restored.followUpAllowed("v"));
    restored.record(ROOT, "v", "mission", 1);
    EXPECT_THROW(restored.log(ROOT, id, completed), std::logic_error);
    EXPECT_THROW(restored.log(ROOT, id, {{"source", "Dive"}, {"action", "Awaiting validation"}, {"diveId", "v"}, {"text", ""}}), std::logic_error);
    const auto profile = restored.state(ROOT, flows).at("crewmates")[0];
    const auto& dive = profile.at("dives")[0];
    EXPECT_EQ(dive.at("status"), "completed");
    EXPECT_EQ(dive.at("objective"), "Review");
    EXPECT_EQ(dive.at("followUpAllowed"), true);
    EXPECT_EQ(dive.at("turns").size(), 3u);
    EXPECT_EQ(profile.at("logbook").size(), 3u);
    restored.eraseDive("v");
    EXPECT_FALSE(restored.followUpAllowed("v"));
}

TEST_F(CrewmateStoreTest, ResumesAfterInputButKeepsValidationPendingAcrossPlainMessagesAndRetraction) {
    FlowStore flows(directory);
    CrewmateStore store(directory);
    const auto id = store.apply(ROOT, save(), flows);
    store.bind(ROOT, id, "v", "Dive", "You");
    auto current = [&] { return store.state(ROOT, flows).at("crewmates")[0].at("dives")[0]; };
    store.record(ROOT, "v", "first", 1);
    EXPECT_EQ(current().at("status"), "running");
    store.log(ROOT, id, {{"source", "Dive"}, {"action", "Waiting for input"}, {"diveId", "v"}, {"text", ""}});
    EXPECT_EQ(current().at("status"), "paused");
    store.setDiveRunning("v", true);
    EXPECT_EQ(current().at("status"), "running");
    const auto request = store.log(ROOT, id, {{"source", "Dive"}, {"action", "Awaiting validation"}, {"diveId", "v"}, {"text", ""}});
    EXPECT_EQ(current().at("pauseReason"), "validation");
    store.record(ROOT, "v", "second", 1);
    EXPECT_EQ(current().at("status"), "running");
    EXPECT_EQ(current().at("validationId"), request);
    EXPECT_THROW(store.record(ROOT, "v", "busy", 1, request), std::logic_error);
    EXPECT_FALSE(current().contains("pauseReason"));
    store.retract("v", "second");
    EXPECT_EQ(current().at("pauseReason"), "validation");
    EXPECT_EQ(current().at("validationId"), request);
}

TEST_F(CrewmateStoreTest, OnlyConsumesTheCurrentValidationOnceWithTheRecordedTurn) {
    FlowStore flows(directory);
    const json validation{{"source", "Dive"}, {"action", "Awaiting validation"}, {"diveId", "v"}, {"text", ""}};
    const json completion{{"source", "Dive"}, {"action", "Completed"}, {"diveId", "v"}, {"text", ""}};
    std::string id, first;
    {
        CrewmateStore store(directory);
        id = store.apply(ROOT, save(), flows);
        store.bind(ROOT, id, "v", "Dive", "You");
        store.bind(ROOT, id, "other", "Other", "You");
        first = store.log(ROOT, id, validation);
        EXPECT_THROW(store.log(ROOT, id, completion), std::logic_error);
        EXPECT_THROW(store.log(ROOT, id, validation), std::logic_error);
        EXPECT_EQ(store.lastEvent("v"), first);
        EXPECT_THROW(store.record(ROOT, "other", "wrong", 1, first), std::logic_error);
        store.log(ROOT, id, {{"source", "You"}, {"action", "Received message"}, {"diveId", "v"}, {"text", "Approved"}});
        for (const auto* action : {"Paused", "Cancelled", "Failed", "Waiting for input"}) {
            store.log(ROOT, id, {{"source", "Dive"}, {"action", action}, {"diveId", "v"}, {"text", ""}});
            EXPECT_EQ(store.validationId("v"), first);
        }
        store.record(ROOT, "v", "followup", 1);
    }
    CrewmateStore store(directory);
    EXPECT_EQ(store.validationId("v"), first);
    EXPECT_THROW(store.record(ROOT, "v", "followup", 1, first), std::exception);
    EXPECT_EQ(store.validationId("v"), first);
    store.record(ROOT, "v", "decision", 1, first);
    EXPECT_TRUE(store.validationId("v").empty());
    EXPECT_THROW(store.record(ROOT, "v", "duplicate", 1, first), std::logic_error);
    const auto second = store.log(ROOT, id, validation);
    EXPECT_NE(first, second);
    EXPECT_THROW(store.record(ROOT, "v", "stale", 1, first), std::logic_error);
    EXPECT_EQ(store.validationId("v"), second);
    store.record(ROOT, "v", "second", 1, second);
    store.log(ROOT, id, completion);
    EXPECT_TRUE(store.diveCompleted("v"));
    EXPECT_TRUE(store.validationId("v").empty());
}

TEST_F(CrewmateStoreTest, CanDecideLegacyValidationWithoutALogbookEntry) {
    FlowStore flows(directory);
    {
        CrewmateStore store(directory);
        const auto id = store.apply(ROOT, save(), flows);
        store.bind(ROOT, id, "v", "Dive", "You");
    }
    SessionDatabase(directory / "crewmates.sqlite").execute("UPDATE voyages SET pause_reason='validation' WHERE session='v'");
    const auto dive = CrewmateStore(directory).state(ROOT, flows).at("crewmates")[0].at("dives")[0];
    const auto validation = dive.at("validationId").get<std::string>();
    EXPECT_FALSE(validation.empty());
    CrewmateStore restored(directory);
    EXPECT_EQ(restored.validationId("v"), validation);
    restored.record(ROOT, "v", "decision", 1, validation);
    EXPECT_TRUE(restored.validationId("v").empty());
}

TEST_F(CrewmateStoreTest, MigratesLegacyDiveStatesWithoutReopeningCompletedWorkOrClosingRouters) {
    FlowStore flows(directory);
    {
        CrewmateStore store(directory);
        const auto id = store.apply(ROOT, save(), flows);
        for (const auto* key : {"idle", "waiting", "failed", "stopped", "completed"}) store.bind(ROOT, id, key, key, "You");
        store.bind(ROOT, id, "router", "Router", "Trigger", "routing");
        store.bind(ROOT, id, "direct", "Global", "You", "session");
    }
    SessionDatabase(directory / "crewmates.sqlite").execute(R"(
        ALTER TABLE voyages DROP COLUMN pause_reason;
        UPDATE voyages SET status=session WHERE kind='voyage';
        UPDATE voyages SET status='completed' WHERE kind='session';
        PRAGMA user_version=5;
    )");
    CrewmateStore restored(directory);
    EXPECT_TRUE(restored.diveCompleted("completed"));
    EXPECT_FALSE(restored.diveCompleted("direct"));
    const auto crewmate = restored.state(ROOT, flows).at("crewmates")[0];
    EXPECT_EQ(crewmate.at("routing").size(), 1u);
    ASSERT_EQ(crewmate.at("dives").size(), 5u);
    for (const auto& dive : crewmate.at("dives")) {
        const auto& key = dive.at("sessionId");
        EXPECT_EQ(dive.at("status"), key == "completed" ? "completed" : "paused");
        if (key == "idle" || key == "completed") EXPECT_FALSE(dive.contains("pauseReason"));
        else EXPECT_EQ(dive.at("pauseReason"), "interrupted");
    }
}

TEST_F(CrewmateStoreTest, BoundsRoutingWhileKeepingActiveRoutersAddressableAndTheirHistoryIntact) {
    FlowStore flows(directory);
    CrewmateStore store(directory);
    const auto id = store.apply(ROOT, save(), flows);
    for (int i = 0; i < 51; ++i)
        store.bind(ROOT, id, "router" + std::to_string(i), "Route", "Hook", "routing");
    EXPECT_EQ(store.state(ROOT, flows).at("crewmates")[0].at("routing").size(), 50u);
    const auto current = store.state(ROOT, flows, "router0").at("crewmates")[0].at("routing");
    ASSERT_EQ(current.size(), 1u);
    EXPECT_EQ(current[0].at("sessionId"), "router0");
    const auto result = store.log(ROOT, id, {{"source", "Routing"}, {"action", "Completed"},
        {"routingId", "router0"}, {"text", "No action"}});
    const auto crewmate = store.state(ROOT, flows, "router0").at("crewmates")[0];
    EXPECT_TRUE(crewmate.at("routing").empty());
    EXPECT_EQ(crewmate.at("logbook")[0].at("id"), result);
    EXPECT_EQ(store.lastEvent("router0"), result);
    EXPECT_EQ(store.kind("router0"), "routing");
}

TEST_F(CrewmateStoreTest, RejectsLogbookLinksOutsideTheOwnerAndWrongContextKinds) {
    FlowStore flows(directory);
    CrewmateStore store(directory);
    const auto id = store.apply(ROOT, save(), flows);
    const auto peer = store.apply(ROOT, save("Peer"), flows);
    store.bind(ROOT, id, "v", "Dive", "You");
    store.bind(ROOT, peer, "s", "Global", "You", "session");
    store.apply(ROOT, {{"type", "crewmate.listen"}, {"crewmateId", peer}, {"revision", 1},
        {"listener", {{"kind", "webhook"}, {"name", "Hook"}, {"text", "Review"}}}}, flows);
    const auto trigger = store.state(ROOT, flows).at("crewmates")[1].at("listeners")[0].at("id");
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

WebhookEvent webhook(const std::string& id) {
    WebhookEvent event;
    event.crewmateId = id;
    event.account = "account";
    event.source = "slack";
    event.eventId = "e1";
    event.conversation = {"team", "channel:one", "thread"};
    return event;
}

void receive(CrewmateStore& store, const WebhookEvent& event, const std::string& router) {
    store.log(ROOT, event.crewmateId, {{"source", "Webhook"}, {"action", "Received trigger"}, {"text", ""},
        {"routingId", router}}, [&](const auto&) { store.claimWebhook(ROOT, event, router); });
}

void decide(CrewmateStore& store, const WebhookEvent& event, const std::string& router, const std::string& dive) {
    store.log(ROOT, event.crewmateId, {{"source", "Webhook"}, {"action", dive.empty() ? "Skipped" : "Created dive"},
        {"text", ""}, {"routingId", router}, {"diveId", dive}},
        [&](const auto&) { store.resolveWebhook(ROOT, event, router, dive); });
}

TEST_F(CrewmateStoreTest, ScopesWebhookReceiptsByDeliveryAndClaimsByConversation) {
    FlowStore flows(directory);
    CrewmateStore store(directory);
    const auto id = store.apply(ROOT, save(), flows);
    const auto first = webhook(id);
    auto next = first;
    next.eventId = "e2";
    store.bind(ROOT, id, "r1", "Route", "Webhook", "routing");
    store.bind(ROOT, id, "r2", "Route", "Webhook", "routing");
    store.bind(ROOT, id, "v", "Dive", "Webhook");
    EXPECT_EQ(store.webhookStatus(ROOT, first), "ready");
    receive(store, first, "r1");
    EXPECT_EQ(store.webhookStatus(ROOT, first), "duplicate");
    EXPECT_EQ(store.webhookStatus(ROOT, next), "busy");
    EXPECT_THROW(receive(store, first, "r2"), std::runtime_error);
    EXPECT_THROW(receive(store, next, "r2"), std::runtime_error);
    EXPECT_EQ(store.logbook(ROOT, id).size(), 1u);
    auto distinct = first;
    distinct.conversation = {"team:channel", "one", "thread"};
    EXPECT_EQ(store.webhookStatus(ROOT, distinct), "duplicate");
    distinct.eventId = next.eventId;
    auto account = first, source = first, peer = first;
    account.account = "another account";
    source.source = "other";
    peer.crewmateId = store.apply(ROOT, save("Peer"), flows);
    for (const auto& event : {account, source, peer, distinct}) EXPECT_EQ(store.webhookStatus(ROOT, event), "ready");
    decide(store, first, "r1", "v");
    for (const auto& event : {account, source, peer, distinct}) EXPECT_TRUE(store.webhookDive(ROOT, event).empty());
    EXPECT_EQ(store.webhookStatus(ROOT, next), "ready");
    EXPECT_EQ(store.webhookDive(ROOT, next), "v");
    receive(store, next, "r2");
    decide(store, next, "r2", "");
    EXPECT_EQ(store.webhookDive(ROOT, next), "v");
}

TEST_F(CrewmateStoreTest, KeepsWebhookReceiptsWhenRoutersDisappearAndPurgesOnlyTheDeletedOwner) {
    FlowStore flows(directory);
    WebhookEvent event;
    {
        CrewmateStore store(directory);
        const auto id = store.apply(ROOT, save(), flows);
        event = webhook(id);
        store.bind(ROOT, id, "v", "Dive", "Webhook");
        for (const auto* router : {"r1", "r2", "r3"}) store.bind(ROOT, id, router, "Route", "Webhook", "routing");
        receive(store, event, "r1");
        decide(store, event, "r1", "v");
        store.eraseDive("r1");
        event.eventId = "e2";
        receive(store, event, "r2");
        store.eraseDive("r2");
        EXPECT_EQ(store.webhookStatus(ROOT, event), "duplicate");
        event.eventId = "e3";
        EXPECT_EQ(store.webhookStatus(ROOT, event), "ready");
        receive(store, event, "r3"); // interrupted before a decision
    }
    CrewmateStore store(directory);
    EXPECT_EQ(store.webhookStatus(ROOT, event), "duplicate");
    event.eventId = "e4";
    EXPECT_EQ(store.webhookStatus(ROOT, event), "ready");
    EXPECT_EQ(store.webhookDive(ROOT, event), "v");
    store.eraseDive("v");
    EXPECT_TRUE(store.webhookDive(ROOT, event).empty());
    event.eventId = "e1";
    EXPECT_EQ(store.webhookStatus(ROOT, event), "duplicate");
    const auto peer = webhook(store.apply(ROOT, save("Peer"), flows));
    store.bind(ROOT, peer.crewmateId, "other", "Route", "Webhook", "routing");
    receive(store, peer, "other");
    store.apply(ROOT, {{"type", "crewmate.delete"}, {"crewmateId", event.crewmateId}, {"revision", 1}, {"permanent", true}}, flows);
    EXPECT_THROW(store.webhookStatus(ROOT, event), std::invalid_argument);
    EXPECT_THROW(store.webhookDive(ROOT, event), std::invalid_argument);
    store.finishDeletion(event.crewmateId);
    EXPECT_EQ(store.webhookStatus(ROOT, peer), "duplicate");
    SessionDatabase db(directory / "crewmates.sqlite", true);
    SessionDatabase::Statement remaining(db, "SELECT count(*) FROM webhook_receipts");
    ASSERT_TRUE(remaining.step());
    EXPECT_EQ(remaining.integer(0), 1);
}

TEST_F(CrewmateStoreTest, RollsBackWebhookClaimsAndRejectsMismatchedDecisions) {
    FlowStore flows(directory);
    CrewmateStore store(directory);
    const auto id = store.apply(ROOT, save(), flows);
    const auto event = webhook(id);
    store.bind(ROOT, id, "r", "Route", "Webhook", "routing");
    store.bind(ROOT, id, "other", "Route", "Webhook", "routing");
    store.bind(ROOT, id, "v", "Dive", "Webhook");
    store.bind(ROOT, store.apply(ROOT, save("Peer"), flows), "foreign", "Dive", "Webhook");
    EXPECT_THROW(store.webhookStatus(OTHER, event), std::invalid_argument);
    EXPECT_THROW(store.webhookDive(OTHER, event), std::invalid_argument);
    EXPECT_THROW(store.claimWebhook(OTHER, event, "r"), std::invalid_argument);
    EXPECT_THROW(store.claimWebhook(ROOT, event, "v"), std::invalid_argument);
    const json entry{{"source", "Webhook"}, {"action", "Received trigger"}, {"text", ""}, {"routingId", "r"}};
    EXPECT_THROW(store.log(ROOT, id, entry, [&](const auto&) {
        store.claimWebhook(ROOT, event, "r");
        throw std::runtime_error("Interrupted");
    }), std::runtime_error);
    EXPECT_EQ(store.webhookStatus(ROOT, event), "ready");
    receive(store, event, "r");
    EXPECT_THROW(store.resolveWebhook(OTHER, event, "r", "v"), std::invalid_argument);
    EXPECT_THROW(store.resolveWebhook(ROOT, event, "r", "foreign"), std::invalid_argument);
    EXPECT_THROW(store.resolveWebhook(ROOT, event, "r", "other"), std::invalid_argument);
    EXPECT_THROW(decide(store, event, "other", "v"), std::logic_error);
    EXPECT_THROW(store.log(ROOT, id, entry, [&](const auto&) {
        store.resolveWebhook(ROOT, event, "r", "v");
        throw std::runtime_error("Interrupted");
    }), std::runtime_error);
    EXPECT_TRUE(store.webhookDive(ROOT, event).empty());
    EXPECT_EQ(store.logbook(ROOT, id).size(), 1u);
    decide(store, event, "r", "v");
    EXPECT_THROW(decide(store, event, "r", ""), std::logic_error);
}

TEST_F(CrewmateStoreTest, NavigationCanAttachByIdButOnlyListsAndDeletesWithItsDiscussion) {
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
        auto& store = registry.crewmates();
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
    EXPECT_EQ(registry.crewmates().navigationFor(discussion), navigation);
    active.reset();
    registry.deleteSession(discussion);
    EXPECT_FALSE(fs::exists(directory / discussion));
    EXPECT_FALSE(fs::exists(directory / navigation));
    EXPECT_TRUE(registry.crewmates().discussionFor(navigation).empty());
    EXPECT_TRUE(registry.crewmates().navigationFor(discussion).empty());
    EXPECT_TRUE(registry.crewmates().state(ROOT, registry.flows()).at("crewmates").at(0).at("dives").empty());
}

TEST_F(CrewmateStoreTest, ScopesNotesAndProjectsOnlyExplicitExchangeMessagesOnBothSides) {
    FlowStore flows(directory);
    CrewmateStore store(directory);
    const auto peer = store.apply(ROOT, save("Peer"), flows);
    auto create = save();
    create["cocrewmateIds"] = {peer};
    const auto id = store.apply(ROOT, create, flows);
    store.bind(ROOT, id, "a", "First", "You");
    store.bind(ROOT, peer, "b", "Second", "Captain");
    store.renameDive("a", "Migration review");
    EXPECT_THROW(store.apply(ROOT, {{"type", "crewmate.note"}, {"crewmateId", id}, {"text", "password=example"}}, flows),
        std::invalid_argument);
    json note = {{"type", "crewmate.note"}, {"crewmateId", id}, {"text", "General"}};
    store.apply(ROOT, note, flows);
    note.update({{"sessionId", "a"}, {"text", "Private"}});
    store.apply(ROOT, note, flows);
    note["sessionId"] = "b";
    EXPECT_THROW(store.apply(ROOT, note, flows), std::invalid_argument);
    EXPECT_THROW(store.exchange(ROOT, "b", "a", "Unlinked"), std::invalid_argument);
    store.exchange(ROOT, "a", "b", "Question");
    auto reverse = save("Peer");
    reverse.update({{"crewmateId", peer}, {"revision", 1}, {"cocrewmateIds", {id}}});
    store.apply(ROOT, reverse, flows);
    store.exchange(ROOT, "b", "a", "Answer");
    const auto crewmates = store.state(ROOT, flows).at("crewmates");
    const auto& first = crewmates.at(1).at("dives").at(0);
    const auto& second = crewmates.at(0).at("dives").at(0);
    EXPECT_EQ(first.at("title"), "Migration review");
    EXPECT_EQ(crewmates.at(1).at("revision"), 1);
    EXPECT_EQ(crewmates.at(1).at("memories").at(0).at("text"), "General");
    EXPECT_EQ(first.at("memories").at(0).at("text"), "Private");
    EXPECT_TRUE(second.at("memories").empty());
    const auto& sent = first.at("exchanges").at(0);
    const auto& received = second.at("exchanges").at(0);
    EXPECT_EQ(sent.at("sessionId"), "b");
    EXPECT_EQ(received.at("sessionId"), "a");
    EXPECT_EQ(sent.at("messages"), received.at("messages"));
    ASSERT_EQ(sent.at("messages").size(), 2u);
    EXPECT_EQ(sent.at("messages").at(0).at("crewmateId"), id);
    EXPECT_EQ(sent.at("messages").at(1).at("text"), "Answer");
    note["id"] = first.at("memories").at(0).at("id");
    note.erase("sessionId");
    EXPECT_THROW(store.apply(ROOT, note, flows), std::invalid_argument);
    note.update({{"sessionId", "a"}, {"text", "Edited"}});
    store.apply(ROOT, note, flows);
    note["text"] = "";
    store.apply(ROOT, note, flows);
    EXPECT_THROW(store.apply(ROOT, note, flows), std::invalid_argument);
    store.eraseDive("a");
    const auto latest = store.state(ROOT, flows).at("crewmates");
    EXPECT_TRUE(latest.at(1).at("dives").empty());
    EXPECT_TRUE(latest.at(0).at("dives").at(0).at("exchanges").empty());
    EXPECT_EQ(latest.at(1).at("memories").size(), 1u);
}

TEST_F(CrewmateStoreTest, CoalescesMissedIntervalsAndRetainsHistoricalListenerMembership) {
    FlowStore flows(directory);
    CrewmateStore store(directory);
    const auto peer = store.apply(ROOT, save("Peer"), flows);
    auto create = save();
    create["cocrewmateIds"] = {peer};
    const auto id = store.apply(ROOT, create, flows);
    store.bind(ROOT, peer, "b", "Second", "You");
    store.bind(ROOT, id, "a", "First", "You");
    json request = {{"type", "crewmate.listen"}, {"crewmateId", id}, {"revision", 1},
        {"listener", {{"kind", "interval"}, {"name", "Watch"}, {"text", "Review"}, {"minutes", 0}}}};
    EXPECT_THROW(store.apply(ROOT, request, flows), std::invalid_argument);
    request["listener"]["minutes"] = 1;
    request["listener"]["targetSessionId"] = "unknown";
    EXPECT_THROW(store.apply(ROOT, request, flows), std::invalid_argument);
    request["listener"]["targetSessionId"] = "a";
    store.apply(ROOT, request, flows);
    const auto timer = store.state(ROOT, flows).at("crewmates").at(1).at("listeners").at(0);
    const auto deadline = store.nextDeadline().value();
    EXPECT_TRUE(store.due(deadline - 1).empty());
    const auto due = store.due(deadline + 121000);
    ASSERT_EQ(due.size(), 1u);
    EXPECT_EQ(due.front().first, ROOT);
    EXPECT_EQ(due.front().second, timer.at("id").get<std::string>());
    EXPECT_TRUE(store.due(deadline + 121000).empty());
    EXPECT_EQ(CrewmateStore(directory).nextDeadline(), deadline + 180000);
    store.apply(ROOT, {{"type", "crewmate.unlisten"}, {"crewmateId", id}, {"revision", 2}, {"id", timer.at("id")}}, flows);
    EXPECT_FALSE(store.nextDeadline());
    request["revision"] = 3;
    request["listener"] = {{"kind", "dive"}, {"name", "After"}, {"sourceSessionId", "a"}, {"text", "Summarize"}};
    EXPECT_THROW(store.apply(ROOT, request, flows), std::invalid_argument);
    request["listener"]["sourceSessionId"] = "b";
    request["addedBy"] = "Captain";
    store.apply(ROOT, request, flows);
    request.erase("addedBy");
    request["revision"] = 4;
    request["listener"] = {{"kind", "webhook"}, {"name", "Hook"}, {"text", "Discuss"}};
    store.apply(ROOT, request, flows);
    store.eraseDive("b");
    const auto crewmate = store.state(ROOT, flows).at("crewmates").at(1);
    ASSERT_EQ(crewmate.at("revision"), 6);
    EXPECT_EQ(crewmate.at("revisions").at(1).at("listeners").at(0), timer);
    EXPECT_TRUE(crewmate.at("revisions").at(2).at("listeners").empty());
    EXPECT_EQ(crewmate.at("revisions").at(4).at("listeners").size(), 2u);
    EXPECT_EQ(crewmate.at("revisions").at(4).at("listeners").at(0).at("addedBy"), "Captain");
    ASSERT_EQ(crewmate.at("listeners").size(), 1u);
    EXPECT_EQ(crewmate.at("listeners").at(0).at("kind"), "webhook");
}

TEST_F(CrewmateStoreTest, LimitsObservationToOtherDivesOfTheSameActiveCrewmateAndRejectsLoops) {
    FlowStore flows(directory);
    CrewmateStore store(directory);
    const auto id = store.apply(ROOT, save(), flows);
    for (const auto* key : {"a", "b", "c"}) store.bind(ROOT, id, key, key, "You");
    store.bind(ROOT, id, "s", "Session", "You", "session");
    store.bind(ROOT, id, "r", "Route", "Listener", "routing");
    store.bind(ROOT, store.apply(ROOT, save("Peer"), flows), "p", "Peer", "You");
    store.bind(OTHER, store.apply(OTHER, save(), flows), "other", "Other", "You");
    json listen{{"action", "listen"}, {"sessionId", "b"}, {"subscribe", true}};
    EXPECT_THROW(store.coordinateDive(OTHER, "a", listen, 0), std::invalid_argument);
    for (const auto* key : {"a", "s", "r", "p", "other", "unknown"}) {
        const json wait{{"action", "wait"}, {"sessionIds", {"b", key}}};
        EXPECT_THROW(store.coordinateDive(ROOT, "a", wait, 0), std::invalid_argument);
        if (key != std::string("a")) EXPECT_THROW(store.coordinateDive(ROOT, key, listen, 0), std::invalid_argument);
    }
    for (const auto& invalid : json::parse(R"([{"sessionIds":[]},{"sessionIds":["b","b"]},{"mode":"some"},
            {"state":"idle"},{"timeoutSeconds":false},{"timeoutSeconds":1.5},{"timeoutSeconds":0},{"timeoutSeconds":86401}])")) {
        json wait{{"action", "wait"}, {"sessionIds", {"b"}}};
        wait.update(invalid);
        EXPECT_THROW(store.coordinateDive(ROOT, "a", wait, 0), std::invalid_argument);
    }
    auto invalid = listen;
    invalid.erase("subscribe");
    EXPECT_THROW(store.coordinateDive(ROOT, "a", invalid, 0), std::invalid_argument);
    invalid["subscribe"] = 1;
    EXPECT_THROW(store.coordinateDive(ROOT, "a", invalid, 0), std::invalid_argument);
    EXPECT_FALSE(store.nextDeadline());
    EXPECT_EQ(store.coordinateDive(ROOT, "a", listen, 10).at("deadlineMs"), 3600010);
    listen["sessionId"] = "a";
    EXPECT_THROW(store.coordinateDive(ROOT, "b", listen, 10), std::invalid_argument);
    listen["sessionId"] = "c";
    EXPECT_EQ(store.coordinateDive(ROOT, "b", listen, 10).at("status"), "subscribed");
    const json cycle{{"action", "wait"}, {"sessionIds", {"a"}}};
    EXPECT_THROW(store.coordinateDive(ROOT, "c", cycle, 10), std::invalid_argument);
    store.observeDive("c", "turn", "final", 11);
    ASSERT_FALSE(store.pendingDiveObservers().empty());
    store.apply(ROOT, {{"type", "crewmate.delete"}, {"crewmateId", id}, {"revision", 1}, {"permanent", true}}, flows);
    EXPECT_THROW(store.coordinateDive(ROOT, "a", listen, 12), std::invalid_argument);
    EXPECT_FALSE(store.nextDeadline());
    EXPECT_TRUE(store.pendingDiveObservers().empty());
    store.finishDeletion(id);
}

TEST_F(CrewmateStoreTest, WaitsForCurrentAnyOrAllAndDeliversOnlyOnceAcrossRestart) {
    FlowStore flows(directory);
    json wait{{"action", "wait"}, {"sessionIds", {"b", "a"}}, {"state", "running"}};
    {
        CrewmateStore store(directory);
        const auto id = store.apply(ROOT, save(), flows);
        for (const auto* key : {"a", "b", "all", "any"}) store.bind(ROOT, id, key, key, "You");
        EXPECT_EQ(store.coordinateDive(ROOT, "all", wait, 0).at("status"), "waiting");
        wait["mode"] = "any";
        EXPECT_EQ(store.coordinateDive(ROOT, "any", wait, 0).at("status"), "waiting");
        store.setDiveRunning("a", true);
        store.observeDive("a", {}, {}, 1);
        store.observeDive("a", {}, {}, 2);
        EXPECT_EQ(store.pendingDiveObservers(), std::vector<std::string>{"any"});
        store.setDiveRunning("a", false);
        store.observeDive("a", {}, {}, 3);
        store.setDiveRunning("b", true);
        store.observeDive("b", {}, {}, 4);
        EXPECT_TRUE(store.takeDiveEvents("all").empty());
        store.setDiveRunning("a", true);
        store.observeDive("a", {}, {}, 5);
        EXPECT_FALSE(store.nextDeadline());
    }
    CrewmateStore store(directory);
    store.expireDiveObservations(6);
    const auto any = store.takeDiveEvents("any");
    ASSERT_EQ(any.size(), 1u);
    EXPECT_EQ(any[0].at("status"), "satisfied");
    EXPECT_EQ(any[0].at("states"), json::parse(R"([{"sessionId":"b","status":"paused"},{"sessionId":"a","status":"running"}])"));
    const auto all = store.takeDiveEvents("all");
    ASSERT_EQ(all.size(), 1u);
    EXPECT_EQ(all[0].at("mode"), "all");
    EXPECT_EQ(all[0].at("states")[0].at("status"), "running");
    EXPECT_TRUE(store.takeDiveEvents("any").empty());
    wait["state"] = "paused";
    EXPECT_EQ(store.coordinateDive(ROOT, "any", wait, 7).at("status"), "satisfied");
    EXPECT_FALSE(store.nextDeadline());
    EXPECT_TRUE(store.pendingDiveObservers().empty());
}

TEST_F(CrewmateStoreTest, DeadlineWinsOverSimultaneousFinalAndKeepsPartialStatesAcrossRestart) {
    FlowStore flows(directory);
    std::string id;
    {
        CrewmateStore store(directory);
        id = store.apply(ROOT, save(), flows);
        for (const auto* key : {"a", "b", "watch"}) store.bind(ROOT, id, key, key, "You");
        const json wait{{"action", "wait"}, {"sessionIds", {"a", "b"}}, {"timeoutSeconds", 1}};
        const json listen{{"action", "listen"}, {"sessionId", "b"}, {"subscribe", true}, {"timeoutSeconds", 1}};
        EXPECT_EQ(store.coordinateDive(ROOT, "watch", wait, 100).at("status"), "waiting");
        store.coordinateDive(ROOT, "watch", listen, 100);
        store.log(ROOT, id, {{"source", "Dive"}, {"action", "Completed"}, {"diveId", "a"}, {"text", ""}});
        store.observeDive("a", "turn", "done", 101);
        EXPECT_TRUE(store.pendingDiveObservers().empty());
    }
    {
        CrewmateStore store(directory);
        EXPECT_EQ(store.nextDeadline(), 1100);
        store.expireDiveObservations(1099);
        EXPECT_TRUE(store.pendingDiveObservers().empty());
        store.log(ROOT, id, {{"source", "Dive"}, {"action", "Completed"}, {"diveId", "b"}, {"text", ""}});
        store.observeDive("b", "turn", "too late", 1100);
        store.expireDiveObservations(1101);
        EXPECT_FALSE(store.nextDeadline());
    }
    CrewmateStore store(directory);
    store.observeDive("b", "turn", "too late", 1102);
    const auto events = store.takeDiveEvents("watch");
    ASSERT_EQ(events.size(), 2u);
    EXPECT_EQ(events[0].at("status"), "expired");
    EXPECT_EQ(events[0].at("states"), json::parse(R"([{"sessionId":"a","status":"completed"},{"sessionId":"b","status":"paused"}])"));
    EXPECT_EQ(events[1].at("status"), "expired");
    EXPECT_FALSE(events[1].contains("text"));
    EXPECT_TRUE(store.pendingDiveObservers().empty());
}

TEST_F(CrewmateStoreTest, ReconcilesInterruptedSourcesButExpiresOverdueWaitsFirstOnStartup) {
    FlowStore flows(directory);
    {
        CrewmateStore store(directory);
        const auto id = store.apply(ROOT, save(), flows);
        for (const auto* key : {"early", "late", "source"}) store.bind(ROOT, id, key, key, "You");
        store.setDiveRunning("source", true);
        json wait{{"action", "wait"}, {"state", "paused"}, {"sessionIds", {"source"}}, {"timeoutSeconds", 1}};
        store.coordinateDive(ROOT, "early", wait, 0);
        wait["timeoutSeconds"] = 86400;
        store.coordinateDive(ROOT, "late", wait, 0);
        EXPECT_EQ(store.nextDeadline(), 1000);
    }
    CrewmateStore store(directory);
    store.expireDiveObservations(1001);
    store.expireDiveObservations(1002);
    const auto early = store.takeDiveEvents("early"), late = store.takeDiveEvents("late");
    ASSERT_EQ(early.size(), 1u);
    ASSERT_EQ(late.size(), 1u);
    EXPECT_EQ(early[0].at("status"), "expired");
    EXPECT_EQ(early[0].at("states")[0].at("status"), "running");
    EXPECT_EQ(late[0].at("status"), "satisfied");
    EXPECT_FALSE(store.nextDeadline());
    const json wait{{"action", "wait"}, {"sessionIds", {"source"}}, {"timeoutSeconds", 1}};
    store.coordinateDive(ROOT, "early", wait, 2000);
    store.coordinateDive(ROOT, "late", wait, 2000);
    EXPECT_TRUE(store.cancelDiveObservations("early")); // Only a registration.
    EXPECT_FALSE(store.cancelDiveObservations("early"));
    store.expireDiveObservations(3000);
    EXPECT_TRUE(store.cancelDiveObservations("late")); // Only the queued timeout.
    EXPECT_FALSE(store.cancelDiveObservations("late"));
    EXPECT_TRUE(store.pendingDiveObservers().empty());
}

TEST_F(CrewmateStoreTest, DeliversFutureFinalsOnceAndCancelsOnlyTheRequestedObservations) {
    FlowStore flows(directory);
    const json listen{{"action", "listen"}, {"sessionId", "source"}, {"subscribe", true}, {"timeoutSeconds", 10}};
    std::string id;
    {
        CrewmateStore store(directory);
        id = store.apply(ROOT, save(), flows);
        for (const auto* key : {"a", "b", "source"}) store.bind(ROOT, id, key, key, "You");
        store.observeDive("source", "old", "not subscribed yet", 0);
        store.coordinateDive(ROOT, "a", listen, 0);
        store.coordinateDive(ROOT, "a", listen, 1);
        store.coordinateDive(ROOT, "b", listen, 1);
        store.observeDive("source", "old", "old replay", 2);
        store.observeDive("source", {}, "state only", 2);
        EXPECT_TRUE(store.pendingDiveObservers().empty());
        store.observeDive("source", "first", "answer", 3);
        store.observeDive("source", "first", "duplicate", 4);
        auto stop = listen;
        stop["subscribe"] = false;
        EXPECT_EQ(store.coordinateDive(ROOT, "b", stop, 5).at("status"), "unsubscribed");
        EXPECT_EQ(store.pendingDiveObservers(), std::vector<std::string>{"a"});
        const auto events = store.takeDiveEvents("a");
        ASSERT_EQ(events.size(), 1u);
        EXPECT_EQ(events[0].at("turnId"), "first");
        EXPECT_EQ(events[0].at("text"), "answer");
    }
    CrewmateStore store(directory);
    store.observeDive("source", "first", "duplicate after restart", 6);
    EXPECT_TRUE(store.pendingDiveObservers().empty());
    store.coordinateDive(ROOT, "b", listen, 7);
    store.observeDive("source", "second", "next", 8);
    EXPECT_TRUE(store.cancelDiveObservations("a"));
    EXPECT_FALSE(store.cancelDiveObservations("a"));
    EXPECT_EQ(store.pendingDiveObservers(), std::vector<std::string>{"b"});
    store.log(ROOT, id, {{"source", "Dive"}, {"action", "Completed"}, {"diveId", "source"}, {"text", ""}});
    store.observeDive("source", {}, {}, 9);
    store.observeDive("source", "third", "last", 9);
    const auto events = store.takeDiveEvents("b");
    ASSERT_EQ(events.size(), 2u);
    EXPECT_EQ(events[0].at("text"), "next");
    EXPECT_EQ(events[1].at("text"), "last");
    store.expireDiveObservations(20000);
    EXPECT_TRUE(store.pendingDiveObservers().empty());
    EXPECT_FALSE(store.nextDeadline());
}

TEST_F(CrewmateStoreTest, ListenerCannotWakeAnOutstandingWaitEarly) {
    FlowStore flows(directory);
    CrewmateStore store(directory);
    const auto id = store.apply(ROOT, save(), flows);
    for (const auto* key : {"watch", "source"}) store.bind(ROOT, id, key, key, "You");
    store.coordinateDive(ROOT, "watch", {{"action", "listen"}, {"sessionId", "source"}, {"subscribe", true}}, 0);
    store.coordinateDive(ROOT, "watch", {{"action", "wait"}, {"sessionIds", {"source"}}, {"timeoutSeconds", 1}}, 0);
    store.observeDive("source", "first", "In progress", 1);
    EXPECT_TRUE(store.pendingDiveObservers().empty());
    store.log(ROOT, id, {{"source", "Dive"}, {"action", "Completed"}, {"diveId", "source"}, {"text", ""}});
    store.observeDive("source", "last", "Done", 999);
    store.expireDiveObservations(1000);
    EXPECT_EQ(store.pendingDiveObservers(), std::vector<std::string>{"watch"});
    const auto events = store.takeDiveEvents("watch");
    ASSERT_EQ(events.size(), 3u);
    EXPECT_EQ(events[0].at("text"), "In progress");
    EXPECT_EQ(events[1].at("status"), "satisfied");
    EXPECT_EQ(events[2].at("text"), "Done");
    EXPECT_FALSE(store.nextDeadline());
    EXPECT_TRUE(store.pendingDiveObservers().empty());
}

TEST_F(CrewmateStoreTest, RemovesQueuedAndActiveObservationsOnCompletionOrTargetDeletion) {
    FlowStore flows(directory);
    CrewmateStore store(directory);
    const auto id = store.apply(ROOT, save(), flows);
    for (const auto* key : {"a", "b", "source", "other"}) store.bind(ROOT, id, key, key, "You");
    const json listen{{"action", "listen"}, {"sessionId", "source"}, {"subscribe", true}};
    const json wait{{"action", "wait"}, {"sessionIds", {"source", "other"}}};
    for (const auto* observer : {"a", "b"}) {
        store.coordinateDive(ROOT, observer, listen, 0);
        store.coordinateDive(ROOT, observer, wait, 0);
    }
    store.observeDive("source", "first", "answer", 1);
    store.log(ROOT, id, {{"source", "Dive"}, {"action", "Completed"}, {"diveId", "a"}, {"text", ""}});
    EXPECT_TRUE(store.pendingDiveObservers().empty());
    EXPECT_THROW(store.coordinateDive(ROOT, "a", listen, 2), std::invalid_argument);
    store.eraseDive("source");
    EXPECT_FALSE(store.nextDeadline());
    EXPECT_TRUE(store.pendingDiveObservers().empty());
    EXPECT_TRUE(store.takeDiveEvents("a").empty());
    EXPECT_TRUE(store.takeDiveEvents("b").empty());
}
}
